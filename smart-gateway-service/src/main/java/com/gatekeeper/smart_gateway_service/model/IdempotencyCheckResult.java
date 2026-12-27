package com.gatekeeper.smart_gateway_service.model;

import org.springframework.http.ResponseEntity;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public class IdempotencyCheckResult {

  public enum Status {
    PROCEED,
    REPLAY,
    SKIPPED
  }

  private final Status status;
  private final String redisKey;
  private final String requestHash;
  private final ResponseEntity<byte[]> cachedResponse;

  public static IdempotencyCheckResult skipped() {
    return new IdempotencyCheckResult(Status.SKIPPED, null, null, null);
  }

  public static IdempotencyCheckResult proceed(String redisKey, String requestHash) {
    return new IdempotencyCheckResult(Status.PROCEED, redisKey, requestHash, null);
  }

  public static IdempotencyCheckResult replay(ResponseEntity<byte[]> cachedResponse) {
    return new IdempotencyCheckResult(Status.REPLAY, null, null, cachedResponse);
  }

  public boolean isReplay() {
    return status == Status.REPLAY;
  }

  public boolean isProceed() {
    return status == Status.PROCEED;
  }

  public boolean isSkipped() {
    return status == Status.SKIPPED;
  }
}
