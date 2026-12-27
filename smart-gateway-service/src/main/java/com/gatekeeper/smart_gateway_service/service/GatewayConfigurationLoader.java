package com.gatekeeper.smart_gateway_service.service;

import java.util.List;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.gatekeeper.smart_gateway_service.client.ManagementApiClient;
import com.gatekeeper.smart_gateway_service.dto.GatewayRoute;

@Component  
public class GatewayConfigurationLoader implements ApplicationRunner{

  private final ManagementApiClient managementApiClient;
  private final RouteRegistry routeRegistry;

  public GatewayConfigurationLoader(ManagementApiClient managementApiClient, RouteRegistry routeRegistry) {
    this.managementApiClient = managementApiClient;
    this.routeRegistry = routeRegistry;
  }

  @Override 
  public void run(ApplicationArguments arguments) {
    refreshGatewayConfiguration();
  }

  public void refreshGatewayConfiguration() {
    List<GatewayRoute> routes = managementApiClient.fetchActiveRoutes();

    routeRegistry.replaceAll(routes);
  }
}
