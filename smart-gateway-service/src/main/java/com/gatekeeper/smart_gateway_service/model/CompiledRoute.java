package com.gatekeeper.smart_gateway_service.model;

import org.springframework.web.util.pattern.PathPattern;

import com.gatekeeper.smart_gateway_service.dto.GatewayRoute;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter 
@AllArgsConstructor 
public class CompiledRoute {
  private GatewayRoute gatewayRoute;
  private PathPattern pathPattern;
  private String sourcePathPrefix;
}
