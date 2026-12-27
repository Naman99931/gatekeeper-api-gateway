package com.gatekeeper.smart_gateway_service.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import com.gatekeeper.smart_gateway_service.dto.GatewayRoute;
import com.gatekeeper.smart_gateway_service.exception.GatewayPolicyException;
import com.gatekeeper.smart_gateway_service.model.IdempotencyCheckResult;
import com.gatekeeper.smart_gateway_service.model.IdempotencyRecord;

import tools.jackson.databind.ObjectMapper;

@Service
public class IdempotencyService {

  private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);
  private static final String KEY_PREFIX = "gateway:idempotency:";
  private static final String REPLAY_HEADER = "X-Idempotency-Replayed";

  private static final Set<String> EXCLUDED_REPLAY_HEADERS = Set.of(
      "connection",
      "keep-alive",
      "proxy-authenticate",
      "proxy-authorization",
      "te",
      "trailer",
      "transfer-encoding",
      "upgrade",
      "content-length",
      "host",
      "x-correlation-id",
      "x-idempotency-replayed",
      "x-ratelimit-limit",
      "x-ratelimit-remaining",
      "retry-after");

  private final StringRedisTemplate redisTemplate;
  private final ObjectMapper objectMapper;
  private final long defaultLockTtlSeconds;
  private final long responseTtlSeconds;

  public IdempotencyService(
      StringRedisTemplate redisTemplate,
      ObjectMapper objectMapper,
      @Value("${gateway.idempotency.lock-ttl-seconds:60}") long defaultLockTtlSeconds,
      @Value("${gateway.idempotency.response-ttl-seconds:86400}") long responseTtlSeconds) {
    this.redisTemplate = redisTemplate;
    this.objectMapper = objectMapper;
    this.defaultLockTtlSeconds = Math.max(defaultLockTtlSeconds, 1L);
    this.responseTtlSeconds = Math.max(responseTtlSeconds, 1L);
  }

  public IdempotencyCheckResult startOrReplay(GatewayRoute route, String method, String requestUri,
    String queryString,
    String idempotencyKey,
    byte[] requestBody) {
      
    if (route == null || !route.isIdempotencyEnabled()) {
      return IdempotencyCheckResult.skipped();
    }
    if (idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
      return IdempotencyCheckResult.skipped();
    }

    String normalizedMethod = method == null ? "" : method.toUpperCase(Locale.ROOT);
    String redisKey = buildRedisKey(route, normalizedMethod, idempotencyKey.trim());
    String requestHash = computeRequestHash(normalizedMethod, requestUri, queryString, requestBody);
    Duration lockTtl = resolveLockTtl(route);

    try {
      String inProgressJson = objectMapper.writeValueAsString(IdempotencyRecord.inProgress(requestHash));
      Boolean acquired = redisTemplate.opsForValue().setIfAbsent(redisKey, inProgressJson, lockTtl);

      if (Boolean.TRUE.equals(acquired)) {
        return IdempotencyCheckResult.proceed(redisKey, requestHash);
      }

      String existingJson = redisTemplate.opsForValue().get(redisKey);
      if (existingJson == null) {
        // Key expired between SETNX and GET; attempt lock acquisition once more.
        Boolean retried = redisTemplate.opsForValue().setIfAbsent(redisKey, inProgressJson, lockTtl);
        if (Boolean.TRUE.equals(retried)) {
          return IdempotencyCheckResult.proceed(redisKey, requestHash);
        }
        existingJson = redisTemplate.opsForValue().get(redisKey);
        if (existingJson == null) {
          throw unavailable();
        }
      }

      IdempotencyRecord existing = objectMapper.readValue(existingJson, IdempotencyRecord.class);
      if (existing == null || existing.getState() == null) {
        throw unavailable();
      }

      if (!Objects.equals(requestHash, existing.getRequestHash())) {
        throw new GatewayPolicyException(
            HttpStatus.UNPROCESSABLE_ENTITY,
            "Idempotency-Key cannot be reused with a different request payload or target",
            "IDEMPOTENCY_KEY_REUSED");
      }

      if (existing.getState() == IdempotencyRecord.State.IN_PROGRESS) {
        throw new GatewayPolicyException(
            HttpStatus.CONFLICT,
            "A request with this Idempotency-Key is currently in progress",
            "IDEMPOTENCY_IN_PROGRESS");
      }

      if (existing.getState() == IdempotencyRecord.State.COMPLETED) {
        return IdempotencyCheckResult.replay(buildReplayedResponse(existing));
      }

      throw unavailable();
    } catch (GatewayPolicyException exception) {
      throw exception;
    } catch (Exception exception) {
      throw unavailable();
    }
  }

  public void complete(IdempotencyCheckResult checkResult, ResponseEntity<byte[]> response) {
    if (checkResult == null || !checkResult.isProceed()
        || checkResult.getRedisKey() == null || response == null) {
      return;
    }

    if (response.getStatusCode().is5xxServerError()) {
      release(checkResult);
      return;
    }

    try {
      Map<String, List<String>> filteredHeaders = filterReplayHeaders(response.getHeaders());
      IdempotencyRecord completedRecord = IdempotencyRecord.completed(
          checkResult.getRequestHash(),
          response.getStatusCode().value(),
          filteredHeaders,
          response.getBody());

      String completedJson = objectMapper.writeValueAsString(completedRecord);
      redisTemplate.opsForValue().set(
          checkResult.getRedisKey(),
          completedJson,
          Duration.ofSeconds(responseTtlSeconds));
    } catch (GatewayPolicyException exception) {
      throw exception;
    } catch (Exception exception) {
      throw unavailable();
    }
  }

  public void release(IdempotencyCheckResult checkResult) {
    if (checkResult == null || !checkResult.isProceed() || checkResult.getRedisKey() == null) {
      return;
    }

    try {
      redisTemplate.delete(checkResult.getRedisKey());
    } catch (Exception exception) {
      log.warn("Failed to release idempotency lock for key {}", checkResult.getRedisKey(), exception);
    }
  }

  private String buildRedisKey(GatewayRoute route, String method, String idempotencyKey) {
    String normalizedMethod = method == null ? "" : method.toUpperCase(Locale.ROOT);
    return KEY_PREFIX
        + route.getOrganizationId() + ":"
        + route.getRouteId() + ":"
        + normalizedMethod + ":"
        + sha256Hex(idempotencyKey.trim().getBytes(StandardCharsets.UTF_8));
  }

  private String computeRequestHash(
      String method,
      String requestUri,
      String queryString,
      byte[] requestBody) {
    String prefix = (method == null ? "" : method) + ":"
        + (requestUri == null ? "" : requestUri) + ":"
        + (queryString == null ? "" : queryString) + ":";
    return sha256Hex(prefix.getBytes(StandardCharsets.UTF_8), requestBody);
  }

  private String sha256Hex(byte[]... parts) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (byte[] part : parts) {
        if (part != null && part.length > 0) {
          digest.update(part);
        }
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 algorithm not available", exception);
    }
  }

  private Duration resolveLockTtl(GatewayRoute route) {
    Integer timeoutMs = route.getResponseTimeoutMs();
    if (timeoutMs == null || timeoutMs <= 0) {
      return Duration.ofSeconds(defaultLockTtlSeconds);
    }
    long routeLockSeconds = (timeoutMs / 1000L) + 10L;
    return Duration.ofSeconds(Math.max(defaultLockTtlSeconds, routeLockSeconds));
  }

  private Map<String, List<String>> filterReplayHeaders(HttpHeaders sourceHeaders) {
    Map<String, List<String>> filtered = new LinkedHashMap<>();
    if (sourceHeaders == null) {
      return filtered;
    }

    sourceHeaders.forEach((name, values) -> {
      if (name != null && values != null && !values.isEmpty()
          && !EXCLUDED_REPLAY_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
        filtered.put(name, new ArrayList<>(values));
      }
    });
    return filtered;
  }

  private ResponseEntity<byte[]> buildReplayedResponse(IdempotencyRecord record) {
    HttpHeaders headers = new HttpHeaders();
    if (record.getHeaders() != null) {
      headers.putAll(record.getHeaders());
    }
    headers.set(REPLAY_HEADER, "true");

    return ResponseEntity.status(record.getStatusCode())
        .headers(headers)
        .body(record.decodeBody());
  }

  private GatewayPolicyException unavailable() {
    return new GatewayPolicyException(
        HttpStatus.SERVICE_UNAVAILABLE,
        "Idempotency check is temporarily unavailable",
        "POLICY_UNAVAILABLE");
  }
}
