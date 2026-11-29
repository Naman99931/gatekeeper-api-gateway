package com.gatekeeper.api_management_service.event;

import java.time.LocalDateTime;
import java.util.UUID;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Service 
public class GatewayConfigurationEventService {
  private final ApplicationEventPublisher eventPublisher;

  public GatewayConfigurationEventService(ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
  }

  public void publishEvent(String changeType, String routeId, Long organizationId, Long configurationVersion) {
    
     eventPublisher.publishEvent(new GatewayConfigurationChangeEvent(
                UUID.randomUUID().toString(), "GATEWAY_CONFIGURATION_CHANGED", changeType,
                organizationId, routeId, configurationVersion, LocalDateTime.now()));
  }
}
