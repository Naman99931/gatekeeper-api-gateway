package com.gatekeeper.smart_gateway_service.controller;

import org.springframework.web.bind.annotation.RestController;

import com.gatekeeper.smart_gateway_service.service.GatewayService;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;

@RestController  
public class GatewayController {
  private final GatewayService gatewayservice;

  public GatewayController(GatewayService gatewayService){
    this.gatewayservice = gatewayService;
  }
  @RequestMapping("/**")
  public ResponseEntity<byte[]> handleRequest(HttpServletRequest request) {
      return gatewayservice.proxy(request);
  }
  
}
