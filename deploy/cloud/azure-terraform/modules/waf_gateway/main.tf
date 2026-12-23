# Hydrogen SIS — Multi-AZ Azure Application Gateway WAF_v2
# Enforces WAF Prevention mode (OWASP 3.2), TLS 1.3 minimum / AppGwSslPolicy20220101S,
# Key Vault TLS certificate reference, and /healthz backend probes.

resource "azurerm_public_ip" "this" {
  name                = "${var.name_prefix}-pip-appgw"
  resource_group_name = var.resource_group_name
  location            = var.location
  allocation_method   = "Static"
  sku                 = "Standard"
  zones               = ["1", "2", "3"]
  tags                = var.tags
}

resource "azurerm_web_application_firewall_policy" "this" {
  name                = "${var.name_prefix}-waf-policy"
  resource_group_name = var.resource_group_name
  location            = var.location
  tags                = var.tags

  policy_settings {
    enabled                     = true
    mode                        = "Prevention"
    request_body_check          = true
    max_request_body_size_in_kb = 128
    file_upload_limit_in_mb     = 100
  }

  managed_rules {
    managed_rule_set {
      type    = "OWASP"
      version = "3.2"
    }

    managed_rule_set {
      type    = "Microsoft_BotManagerRuleSet"
      version = "1.0"
    }
  }
}

resource "azurerm_application_gateway" "this" {
  name                = "${var.name_prefix}-appgw"
  resource_group_name = var.resource_group_name
  location            = var.location
  zones               = ["1", "2", "3"]
  firewall_policy_id  = azurerm_web_application_firewall_policy.this.id
  tags                = var.tags

  identity {
    type         = "UserAssigned"
    identity_ids = [var.gateway_identity_id]
  }

  sku {
    name = "WAF_v2"
    tier = "WAF_v2"
  }

  autoscale_configuration {
    min_capacity = 2
    max_capacity = 10
  }

  ssl_policy {
    policy_type          = var.enforce_tls13_minimum ? "CustomV2" : "Predefined"
    policy_name          = var.enforce_tls13_minimum ? null : "AppGwSslPolicy20220101S"
    min_protocol_version = var.enforce_tls13_minimum ? "TLSv1_3" : null
  }

  ssl_certificate {
    name                = "hydrogen-tls-cert"
    key_vault_secret_id = var.tls_certificate_key_vault_secret_id
  }

  gateway_ip_configuration {
    name      = "appgw-ip-config"
    subnet_id = var.gateway_subnet_id
  }

  frontend_ip_configuration {
    name                 = "appgw-frontend-ip"
    public_ip_address_id = azurerm_public_ip.this.id
  }

  frontend_port {
    name = "port-80"
    port = 80
  }

  frontend_port {
    name = "port-443"
    port = 443
  }

  probe {
    name                                      = "probe-healthz"
    protocol                                  = "Http"
    path                                      = "/healthz"
    interval                                  = 15
    timeout                                   = 5
    unhealthy_threshold                       = 3
    pick_host_name_from_backend_http_settings = true

    match {
      status_code = ["200"]
    }
  }

  backend_address_pool {
    name  = "pool-hydrogen-web"
    fqdns = [var.web_backend_fqdn]
  }

  dynamic "backend_address_pool" {
    for_each = var.hub_backend_fqdn != "" ? [var.hub_backend_fqdn] : []
    content {
      name  = "pool-hydrogen-hub"
      fqdns = [backend_address_pool.value]
    }
  }

  backend_http_settings {
    name                                = "bhs-hydrogen-web"
    cookie_based_affinity               = "Disabled"
    port                                = 80
    protocol                            = "Http"
    request_timeout                     = 60
    pick_host_name_from_backend_address = true
    probe_name                          = "probe-healthz"
  }

  http_listener {
    name                           = "listener-http"
    frontend_ip_configuration_name = "appgw-frontend-ip"
    frontend_port_name             = "port-80"
    protocol                       = "Http"
  }

  http_listener {
    name                           = "listener-https"
    frontend_ip_configuration_name = "appgw-frontend-ip"
    frontend_port_name             = "port-443"
    protocol                       = "Https"
    ssl_certificate_name           = "hydrogen-tls-cert"
  }

  redirect_configuration {
    name                 = "redirect-http-to-https"
    redirect_type        = "Permanent"
    target_listener_name = "listener-https"
    include_path         = true
    include_query_string = true
  }

  request_routing_rule {
    name                       = "rule-https-web"
    priority                   = 100
    rule_type                  = "Basic"
    http_listener_name         = "listener-https"
    backend_address_pool_name  = "pool-hydrogen-web"
    backend_http_settings_name = "bhs-hydrogen-web"
  }

  request_routing_rule {
    name                        = "rule-http-redirect"
    priority                    = 200
    rule_type                   = "Basic"
    http_listener_name          = "listener-http"
    redirect_configuration_name = "redirect-http-to-https"
  }
}
