package com.gatekeeper.smart_gateway_service.model;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;

@Getter 
@Setter 
@AllArgsConstructor 
public class RateLimitResult {
  private boolean allowed;
  private long limit;
  private long remaining;
  private long retryAfterSeconds;

  public static RateLimitResult skipped(){
    return new RateLimitResult(true, 0, 0, 0);
  }
}
