package com.gatekeeper.smart_gateway_service.exception;

import org.springframework.http.HttpStatus;

import lombok.Getter;

@Getter 
public class GatewayPolicyException extends RuntimeException {
  private final HttpStatus status;
    private final String outcome;

    public GatewayPolicyException(HttpStatus status, String message, String outcome) {
        super(message);
        this.status = status;
        this.outcome = outcome;
    }
}
