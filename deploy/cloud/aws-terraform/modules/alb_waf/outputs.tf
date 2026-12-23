output "alb_arn" {
  value = aws_lb.this.arn
}

output "alb_dns_name" {
  value = aws_lb.this.dns_name
}

output "alb_security_group_id" {
  value = aws_security_group.alb.id
}

output "web_target_group_arn" {
  value = aws_lb_target_group.web.arn
}

output "hub_target_group_arn" {
  value = length(aws_lb_target_group.hub) > 0 ? aws_lb_target_group.hub[0].arn : ""
}

output "waf_web_acl_arn" {
  value = aws_wafv2_web_acl.this.arn
}
