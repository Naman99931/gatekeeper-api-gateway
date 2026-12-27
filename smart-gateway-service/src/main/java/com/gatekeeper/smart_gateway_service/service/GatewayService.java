package com.gatekeeper.smart_gateway_service.service;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import com.gatekeeper.smart_gateway_service.dto.GatewayErrorResponse;
import com.gatekeeper.smart_gateway_service.dto.GatewayRoute;
import com.gatekeeper.smart_gateway_service.dto.HeaderRule;
import com.gatekeeper.smart_gateway_service.exception.GatewayPolicyException;
import com.gatekeeper.smart_gateway_service.model.CompiledRoute;
import com.gatekeeper.smart_gateway_service.model.IdempotencyCheckResult;
import com.gatekeeper.smart_gateway_service.model.RateLimitResult;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.ObjectMapper;

@Service 
public class GatewayService {

  private static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
  private static final int DEFAULT_READ_TIMEOUT_MS = 30000;

  private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
      "connection",
      "keep-alive",
      "proxy-authenticate",
      "proxy-authorization",
      "proxy-connection",
      "te",
      "trailer",
      "transfer-encoding",
      "upgrade",
      "host",
      "content-length");

  private final RouteRegistry routeRegistry;
  private final ObjectMapper objectMapper;
  private final RateLimitingService rateLimitingService;
  private final IdempotencyService idempotencyService;

  public GatewayService(
      RouteRegistry routeRegistry,
      ObjectMapper objectMapper,
      RateLimitingService rateLimitingService,
      IdempotencyService idempotencyService) {
    this.routeRegistry = routeRegistry;
    this.objectMapper = objectMapper;
    this.rateLimitingService = rateLimitingService;
    this.idempotencyService = idempotencyService;
  }

  public ResponseEntity<byte[]> proxy(HttpServletRequest request) {
    long startTime = System.nanoTime();
    String outcome = "TARGET_ERROR";
    int statusCode = HttpStatus.INTERNAL_SERVER_ERROR.value();
    boolean rateLimited = false;
    HttpHeaders policyHeaders = new HttpHeaders();

    String correlationId = correlationId(request); 

    Optional<CompiledRoute> matchedRoute = routeRegistry.find(request.getRequestURI());

    if(!matchedRoute.isPresent()) {
      outcome = "ROUTE_NOT_FOUND";
      statusCode = HttpStatus.NOT_FOUND.value();

      return error(HttpStatus.NOT_FOUND, "No route found for path: " + request.getRequestURI(),
                   correlationId, null);
    }

    CompiledRoute compiledRoute = matchedRoute.get();
    GatewayRoute route = compiledRoute.getGatewayRoute();
    Set<String> allowedMethods = route.getAllowedMethods();

    if(!allowedMethods.isEmpty() && !allowedMethods.contains(request.getMethod())) {
      outcome = "METHOD_NOT_ALLOWED";
      statusCode = HttpStatus.METHOD_NOT_ALLOWED.value();

      return error(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed for path: " + request.getRequestURI(),
                   correlationId, null);
    }

    byte[] requestBody;
    try {
      requestBody = request.getInputStream().readAllBytes();
    } catch (IOException exception) {
      return error(HttpStatus.BAD_REQUEST, "Unable to read request body", correlationId, null);
    }

    IdempotencyCheckResult idempotencyResult = IdempotencyCheckResult.skipped();
    try {
      // Implementing Rate Limiting logic here
      RateLimitResult rateLimitResult = rateLimitingService.checkRateLimit(route, request.getRemoteAddr());
      policyHeaders = rateLimitHeaders(rateLimitResult);

      if (!rateLimitResult.isAllowed()) {
        rateLimited = true;
        outcome = "RATE_LIMIT_EXCEEDED";
        statusCode = HttpStatus.TOO_MANY_REQUESTS.value();

        policyHeaders.set("Retry-After", String.valueOf(rateLimitResult.getRetryAfterSeconds()));

        return error(HttpStatus.TOO_MANY_REQUESTS, "Rate limit exceeded for path: " + request.getRequestURI(),
            correlationId, policyHeaders);
      }

      // Idempotency Check
      if (route.isIdempotencyEnabled() && "POST".equalsIgnoreCase(request.getMethod())) {
        idempotencyResult = idempotencyService.startOrReplay(
            route,
            request.getMethod(),
            request.getRequestURI(),
            request.getQueryString(),
            request.getHeader("Idempotency-Key"),
            requestBody);

        if (idempotencyResult.isReplay()) {
          return mergePolicyHeaders(idempotencyResult.getCachedResponse(), policyHeaders, correlationId);
        }
      }
    } catch (GatewayPolicyException exception) {
      outcome = exception.getOutcome();
      statusCode = exception.getStatus().value();
      return error(exception.getStatus(), exception.getMessage(), correlationId, policyHeaders);
    }

    // Forward to downstream target
    try {
      ResponseEntity<byte[]> targetResponse = forwardToTarget(compiledRoute, request, requestBody, correlationId);
      idempotencyService.complete(idempotencyResult, targetResponse);
      return mergePolicyHeaders(targetResponse, policyHeaders, correlationId);
    } catch (GatewayPolicyException exception) {
      outcome = exception.getOutcome();
      statusCode = exception.getStatus().value();
      return error(exception.getStatus(), exception.getMessage(), correlationId, policyHeaders);
    } catch (Exception exception) {
      idempotencyService.release(idempotencyResult);
      return error(HttpStatus.BAD_GATEWAY, "Failed to reach target service", correlationId, policyHeaders);
    }
  }

  private ResponseEntity<byte[]> forwardToTarget(
      CompiledRoute compiledRoute,
      HttpServletRequest request,
      byte[] requestBody,
      String correlationId) {
    GatewayRoute route = compiledRoute.getGatewayRoute();
    URI targetUri = buildTargetUri(compiledRoute, request);
    HttpHeaders outboundHeaders = buildOutboundHeaders(route, request, correlationId);

    RestClient targetClient = buildTargetClient(route);
    RestClient.RequestBodySpec requestSpec = targetClient
        .method(HttpMethod.valueOf(request.getMethod()))
        .uri(targetUri)
        .headers(headers -> headers.putAll(outboundHeaders));

    if (requestBody != null && requestBody.length > 0) {
      requestSpec.body(requestBody);
    }

    return requestSpec.exchange((clientRequest, clientResponse) -> {
      byte[] responseBody = clientResponse.getBody().readAllBytes();
      HttpHeaders responseHeaders = filterResponseHeaders(route, clientResponse.getHeaders());
      return ResponseEntity.status(clientResponse.getStatusCode())
          .headers(responseHeaders)
          .body(responseBody);
    });
  }

  private RestClient buildTargetClient(GatewayRoute route) {
    int readTimeoutMs = (route.getResponseTimeoutMs() != null && route.getResponseTimeoutMs() > 0)
        ? route.getResponseTimeoutMs()
        : DEFAULT_READ_TIMEOUT_MS;

    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(Duration.ofMillis(DEFAULT_CONNECT_TIMEOUT_MS));
    requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

    return RestClient.builder()
        .requestFactory(requestFactory)
        .build();
  }

  private ResponseEntity<byte[]> mergePolicyHeaders(
      ResponseEntity<byte[]> response,
      HttpHeaders policyHeaders,
      String correlationId) {
    HttpHeaders merged = new HttpHeaders();
    if (response.getHeaders() != null) {
      merged.putAll(response.getHeaders());
    }
    if (policyHeaders != null) {
      policyHeaders.forEach(merged::addAll);
    }
    merged.set("X-Correlation-ID", correlationId);
    return ResponseEntity.status(response.getStatusCode())
        .headers(merged)
        .body(response.getBody());
  }

  private URI buildTargetUri(CompiledRoute compiledRoute, HttpServletRequest request) {
    GatewayRoute route = compiledRoute.getGatewayRoute();
    String baseUrl = stripTrailingSlash(route.getTargetBaseUrl());
    String targetPrefix = normalizePrefix(route.getTargetPathPrefix());

    String requestUri = request.getRequestURI();
    String sourcePrefix = compiledRoute.getSourcePathPrefix();
    String remainingPath = requestUri;
    if (sourcePrefix != null && !sourcePrefix.isEmpty() && requestUri.startsWith(sourcePrefix)) {
      remainingPath = requestUri.substring(sourcePrefix.length());
    }

    StringBuilder url = new StringBuilder(baseUrl);
    if (!targetPrefix.isEmpty()) {
      url.append(targetPrefix);
    }
    if (!remainingPath.isEmpty()) {
      if (!remainingPath.startsWith("/")) {
        url.append('/');
      }
      url.append(remainingPath);
    }
    if (request.getQueryString() != null && !request.getQueryString().isEmpty()) {
      url.append('?').append(request.getQueryString());
    }
    return URI.create(url.toString());
  }

  private HttpHeaders buildOutboundHeaders(
      GatewayRoute route,
      HttpServletRequest request,
      String correlationId) {
    HttpHeaders headers = new HttpHeaders();
    Enumeration<String> headerNames = request.getHeaderNames();
    while (headerNames != null && headerNames.hasMoreElements()) {
      String name = headerNames.nextElement();
      if (!HOP_BY_HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
        List<String> values = Collections.list(request.getHeaders(name));
        headers.addAll(name, values);
      }
    }
    headers.set("X-Correlation-ID", correlationId);
    applyHeaderRules(headers, route.getHeaderRules(), "REQUEST");
    return headers;
  }

  private HttpHeaders filterResponseHeaders(GatewayRoute route, HttpHeaders sourceHeaders) {
    HttpHeaders headers = new HttpHeaders();
    if (sourceHeaders != null) {
      sourceHeaders.forEach((name, values) -> {
        if (name != null && values != null && !values.isEmpty()
            && !HOP_BY_HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
          headers.addAll(name, values);
        }
      });
    }
    applyHeaderRules(headers, route.getHeaderRules(), "RESPONSE");
    return headers;
  }

  private void applyHeaderRules(HttpHeaders headers, List<HeaderRule> rules, String direction) {
    if (rules == null || rules.isEmpty()) {
      return;
    }
    for (HeaderRule rule : rules) {
      if (rule.getDirection() == null || !direction.equalsIgnoreCase(rule.getDirection())) {
        continue;
      }
      if (rule.getHeaderName() == null || rule.getAction() == null) {
        continue;
      }
      switch (rule.getAction().toUpperCase(Locale.ROOT)) {
        case "SET" -> headers.set(rule.getHeaderName(), rule.getHeaderValue());
        case "ADD" -> headers.add(rule.getHeaderName(), rule.getHeaderValue());
        case "REMOVE" -> headers.remove(rule.getHeaderName());
        default -> {
        }
      }
    }
  }

  private String stripTrailingSlash(String value) {
    if (value == null) {
      return "";
    }
    int end = value.length();
    while (end > 0 && value.charAt(end - 1) == '/') {
      end--;
    }
    return value.substring(0, end);
  }

  private String normalizePrefix(String prefix) {
    if (prefix == null || prefix.isBlank() || "/".equals(prefix.trim())) {
      return "";
    }
    String trimmed = stripTrailingSlash(prefix.trim());
    return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
  }

  private HttpHeaders rateLimitHeaders(RateLimitResult rateLimitResult) {
    HttpHeaders headers = new HttpHeaders();
    if(rateLimitResult.getLimit() > 0) {
      headers.set("X-RateLimit-Limit", String.valueOf(rateLimitResult.getLimit()));
      headers.set("X-RateLimit-Remaining", String.valueOf(rateLimitResult.getRemaining()));
    }
    return headers;
  }

  private ResponseEntity<byte[]> error(HttpStatus status,
                                         String message,
                                         String correlationId,
                                         HttpHeaders additionalHeaders) {

        GatewayErrorResponse response = new GatewayErrorResponse(status.value(), message,
                correlationId, LocalDateTime.now());

        HttpHeaders headers = additionalHeaders == null ? new HttpHeaders() : additionalHeaders;

        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Correlation-ID", correlationId);

        return ResponseEntity.status(status).headers(headers)
                .body(objectMapper.writeValueAsString(response).getBytes(StandardCharsets.UTF_8));
    }

  private String correlationId(HttpServletRequest request) {
    String correlationId = request.getHeader("X-Correlation-ID");
    if (correlationId == null || correlationId.trim().isEmpty()) {
      return java.util.UUID.randomUUID().toString();
    }
    return correlationId;
  }
}
