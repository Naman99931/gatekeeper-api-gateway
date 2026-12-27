package com.gatekeeper.smart_gateway_service.model;

import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Redis-persisted state for an idempotent request, tracking in-flight locks
 * and completed downstream responses for replay.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class IdempotencyRecord {

  public enum State {
    IN_PROGRESS,
    COMPLETED
  }

  private State state;
  private String requestHash;
  private int statusCode;
  private Map<String, List<String>> headers;
  private String bodyBase64;

  public static IdempotencyRecord inProgress(String requestHash) {
    return new IdempotencyRecord(
        State.IN_PROGRESS,
        requestHash,
        0,
        Collections.emptyMap(),
        null);
  }

  public static IdempotencyRecord completed(
      String requestHash,
      int statusCode,
      Map<String, List<String>> headers,
      byte[] body) {
    String encodedBody = (body == null || body.length == 0)
        ? ""
        : Base64.getEncoder().encodeToString(body);
    Map<String, List<String>> safeHeaders = headers == null ? Collections.emptyMap() : headers;
    return new IdempotencyRecord(
        State.COMPLETED,
        requestHash,
        statusCode,
        safeHeaders,
        encodedBody);
  }

  public byte[] decodeBody() {
    if (bodyBase64 == null || bodyBase64.isEmpty()) {
      return new byte[0];
    }
    return Base64.getDecoder().decode(bodyBase64);
  }
}
