package com.gatekeeper.api_management_service.service;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.gatekeeper.api_management_service.dto.requestDto.HeaderRuleRequest;
import com.gatekeeper.api_management_service.dto.requestDto.RouteRequest;
import com.gatekeeper.api_management_service.dto.requestDto.RouteStatusRequest;
import com.gatekeeper.api_management_service.dto.responseDto.AuditRecordResponse;
import com.gatekeeper.api_management_service.dto.responseDto.RouteResponse;
import com.gatekeeper.api_management_service.dto.responseDto.RouteVersionResponse;
import com.gatekeeper.api_management_service.entity.ApiRoutes;
import com.gatekeeper.api_management_service.entity.ControlPlaneAuditRecords;
import com.gatekeeper.api_management_service.entity.Organization;
import com.gatekeeper.api_management_service.entity.OrganizationStatus;
import com.gatekeeper.api_management_service.entity.RouteConfigurationVersion;
import com.gatekeeper.api_management_service.entity.RouteHeaderRule;
import com.gatekeeper.api_management_service.event.GatewayConfigurationEventService;
import com.gatekeeper.api_management_service.exception.ApiException;
import com.gatekeeper.api_management_service.repository.ApiRouteRepository;
import com.gatekeeper.api_management_service.repository.AuditRepository;
import com.gatekeeper.api_management_service.repository.RouteConfigurationRepository;

import jakarta.validation.Valid;
import tools.jackson.databind.ObjectMapper;


@Service 
public class RouteService {

  private final ApiRouteRepository apiRouteRepository;
  private final TenantContext tenantContext;
  private final AuditService auditService;
  private final ObjectMapper objectMapper;
  private final RouteConfigurationRepository versionRepository;
  private final AuditRepository auditRecordRepository;
  private final GatewayConfigurationEventService configurationEventService;

  public RouteService(ApiRouteRepository apiRouteRepository, TenantContext tenantContext, AuditService auditService, ObjectMapper objectMapper, RouteConfigurationRepository versionRepository, AuditRepository auditRecordRepository, GatewayConfigurationEventService configurationEventService) {
    this.apiRouteRepository = apiRouteRepository;
    this.tenantContext = tenantContext;
    this.auditService = auditService;
    this.objectMapper = objectMapper;
    this.versionRepository = versionRepository;
    this.auditRecordRepository = auditRecordRepository;
    this.configurationEventService = configurationEventService;
  }


  @Transactional 
  public RouteResponse createRoute(RouteRequest request) {
    long startedAt = System.nanoTime();

    Organization organization = tenantContext.getOrganization();
    validateRouteRequest(request, organization);

    if(apiRouteRepository.existsByOrganizationIdAndRouteId(organization.getId(), request.getRouteId())) {
        throw new ApiException(HttpStatus.CONFLICT, "Route ID already exists for this organization");
    }

    ApiRoutes route = new ApiRoutes();
    route.setOrganization(organization);
    route.setConfigurationVersion(1L);
    route.setCreatedAt(LocalDateTime.now());
    route.setUpdatedAt(LocalDateTime.now());
    apply(route, request);

    apiRouteRepository.save(route);

    saveVersion(route, "CREATED");

    auditService.record(organization, "CREATE_ROUTE",
            "API_ROUTE", route.getRouteId(), startedAt,
            "Route configuration version 1 created");

    configurationEventService.publishEvent("CREATED", route.getRouteId(), organization.getId(), route.getConfigurationVersion());
    return RouteResponse.from(route);
  }

  public List<RouteResponse> findAll() {
    Organization organization = tenantContext.getOrganization();
    return toResponses(apiRouteRepository.findAllByOrganizationId(organization.getId()));
  }

  public RouteResponse findById(Long id) {
    Organization organization = tenantContext.getOrganization();
    ApiRoutes route = apiRouteRepository.findByIdAndOrganizationId(id, organization.getId())
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Route not found"));
    return RouteResponse.from(route);
  }

  @Transactional
  public RouteResponse updateRoute(Long id, RouteRequest request) {
    long startedAt = System.nanoTime();
    Organization organization = tenantContext.getOrganization();
    ApiRoutes route = getOwnedRoute(id, organization.getId());

    if(!route.getRouteId().equals(request.getRouteId())) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "routeId cannot be changed");
    }

    validateRouteRequest(request, organization);

    route.setConfigurationVersion(route.getConfigurationVersion() + 1);

    apply(route, request);

    saveVersion(route, "UPDATED");

    auditService.record(organization, "UPDATE_ROUTE", "API_ROUTE",
            route.getRouteId(), startedAt, "Route configuration version " +
                    route.getConfigurationVersion() + " created");

    configurationEventService.publishEvent("UPDATED", route.getRouteId(), organization.getId(), route.getConfigurationVersion());
    return RouteResponse.from(route);
  }

  public RouteResponse changeStatus(Long id, @Valid RouteStatusRequest request) {
    long startedAt = System.nanoTime();
    Organization organization = tenantContext.getOrganization();
    ApiRoutes route = getOwnedRoute(id, organization.getId());

    route.setActive(request.isActive());
    route.setConfigurationVersion(route.getConfigurationVersion() + 1);

    route.setUpdatedAt(LocalDateTime.now());

    String changeType = request.isActive() ? "ACTIVATED" : "DEACTIVATED";
    String action = request.isActive() ? "ACTIVATE_ROUTE" : "DEACTIVATE_ROUTE";

    saveVersion(route, changeType);

    auditService.record(organization, action, "API_ROUTE", route.getRouteId(), startedAt,
            "Route configuration version " + route.getConfigurationVersion() + " created");

    configurationEventService.publishEvent(changeType, route.getRouteId(), organization.getId(), route.getConfigurationVersion());
    return RouteResponse.from(route);
  }

  public void deleteRoute(Long id) {
    long startedAt = System.nanoTime();

    Organization organization = tenantContext.getOrganization();
    ApiRoutes route = getOwnedRoute(id, organization.getId());
    route.setConfigurationVersion(route.getConfigurationVersion() + 1);
    route.setUpdatedAt(LocalDateTime.now());

    saveVersion(route, "DELETED");

    auditService.record(organization, "DELETE_ROUTE", "API_ROUTE", route.getRouteId(), startedAt,
            "Final configuration saved as version " + route.getConfigurationVersion());

    configurationEventService.publishEvent("DELETED", route.getRouteId(), organization.getId(), route.getConfigurationVersion());
    apiRouteRepository.delete(route);
  }

  public List<RouteVersionResponse> getVersions(String routeId) {
    Organization organization = tenantContext.getOrganization();
    List<RouteConfigurationVersion> versions = versionRepository.findAllByOrganizationIdAndRouteIdOrderByVersionNumberDesc(organization.getId(), routeId);
    List<RouteVersionResponse> response = new ArrayList<>();
    for(RouteConfigurationVersion version : versions) {
        response.add(RouteVersionResponse.from(version));
    }
    return response;
  }

  @Transactional(readOnly = true)
  public List<AuditRecordResponse> getAuditRecords() {
      Organization organization = tenantContext.getOrganization();

      List<AuditRecordResponse> response = new ArrayList<AuditRecordResponse>();

      List<ControlPlaneAuditRecords> records = auditRecordRepository
              .findAllByOrganizationIdOrderByCreatedAtDesc(organization.getId());

      for(ControlPlaneAuditRecords record : records) {
          response.add(AuditRecordResponse.from(record));
      }
      return response;
  }

  @Transactional(readOnly = true)
  public List<RouteResponse> findAllActiveForGateway() {
      return toResponses(apiRouteRepository.findAllByActiveTrueAndOrganizationStatus(OrganizationStatus.ACTIVE));
  }

  private ApiRoutes getOwnedRoute(Long id, Long organizationId) {
      return apiRouteRepository.findByIdAndOrganizationId(id, organizationId)
              .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Route not found"));
  }


  private List<RouteResponse> toResponses(List<ApiRoutes> routes) {
    List<RouteResponse> response = new ArrayList<RouteResponse>();
    for(ApiRoutes route : routes) {
        response.add(RouteResponse.from(route));
    }
    return response;
  }

  private void saveVersion(ApiRoutes route, String changeType) {
    RouteConfigurationVersion version = new RouteConfigurationVersion();
    version.setOrganization(route.getOrganization());
    version.setRouteId(route.getRouteId());
    version.setVersionNumber(route.getConfigurationVersion());
    version.setChangeType(changeType);
    version.setConfigurationSnapshot(objectMapper.writeValueAsString(RouteResponse.from(route)));
    version.setCreatedAt(LocalDateTime.now());
    versionRepository.save(version);
  }


  private void apply(ApiRoutes route, RouteRequest request) {
      route.setRouteId(request.getRouteId());
      route.setName(request.getName());
      route.setPathPattern(request.getPathPattern());
      route.setTargetBaseUrl(request.getTargetBaseUrl());
      route.setTargetPathPrefix(request.getTargetPathPrefix());
      route.setRequestsPerMinute(request.getRequestsPerMinute());
      route.setResponseTimeoutMs(request.getResponseTimeoutMs());
      route.setIdempotencyEnabled(request.isIdempotancyEnabled());
      route.setActive(request.isActive());
      route.setAllowedMethods(normalizeMethods(request.getAllowedMethods()));

      route.getHeaderRules().clear();

      for (HeaderRuleRequest rule : request.getHeaderRules()) {
          RouteHeaderRule headerRule = new RouteHeaderRule();
          headerRule.setDirection(rule.getDirection().toUpperCase(Locale.ENGLISH));
          headerRule.setAction(rule.getAction().toUpperCase(Locale.ENGLISH));
          headerRule.setHeaderName(rule.getHeaderName());
          headerRule.setHeaderValue(rule.getHeaderValue());
          headerRule.setRoute(route);
          headerRule.setCreatedAt(LocalDateTime.now());
          headerRule.setUpdatedAt(LocalDateTime.now());

          route.getHeaderRules().add(headerRule);
      } // Closes for loop

  } // Closes apply() method

  private void validateRouteRequest(RouteRequest request, Organization organization) {
      String tenantPrefix = "/" + organization.getSlug() + "/";

      if(!request.getPathPattern().startsWith(tenantPrefix)) {
          throw new IllegalArgumentException("Path pattern must start with tenant prefix: " + tenantPrefix);
      }

      try {
          URI uri = URI.create(request.getTargetBaseUrl());
          if(!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
              throw new IllegalArgumentException();
          }
      } catch(IllegalArgumentException exception) {
        throw new ApiException(HttpStatus.BAD_REQUEST,
                "targetBaseUrl must be a valid HTTP or HTTPS URL");
      }

      normalizeMethods(request.getAllowedMethods());

      for(HeaderRuleRequest rule : request.getHeaderRules()) {
          String direction = rule.getDirection().toUpperCase(Locale.ENGLISH);
          String action = rule.getAction().toUpperCase(Locale.ENGLISH);
          if(!"REQUEST".equals(direction) && !"RESPONSE".equals(direction)) {
              throw new ApiException(HttpStatus.BAD_REQUEST,
                      "Header direction must be REQUEST or RESPONSE");
          }
          if(!"ADD".equals(action) && !"REMOVE".equals(action)) {
              throw new ApiException(HttpStatus.BAD_REQUEST,
                      "Header action must be ADD or REMOVE");
          }
          if("ADD".equals(action) &&
                  (rule.getHeaderValue() == null || rule.getHeaderValue().trim().isEmpty())) {
              throw new ApiException(HttpStatus.BAD_REQUEST, "ADD header rules require headerValue");
          }
      }
  }

  private Set<String> normalizeMethods(Set<String> methods) {
      Set<String> normalized = new HashSet<String>();
      for(String method : methods) {
          String value = method.toUpperCase(Locale.ENGLISH);
          try {
            HttpMethod.valueOf(value);
          }
          catch(IllegalArgumentException exception) {
              throw new ApiException(HttpStatus.BAD_REQUEST,
                      "Invalid HTTP method: " + method);
          }
          normalized.add(value);
      }
      return normalized;              
  }
}