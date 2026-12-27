package com.gatekeeper.smart_gateway_service.dto;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;

@Getter 
@Setter 
@AllArgsConstructor 
public class GatewayErrorResponse {
  private int status;
  private String message;
  private String correlationId;
  private LocalDateTime timestamp;
}
