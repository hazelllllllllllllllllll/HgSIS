output "kms_key_id" {
  value = aws_kms_key.hydrogen_dr_kek.key_id
}

output "kms_key_arn" {
  value = aws_kms_key.hydrogen_dr_kek.arn
}

output "kms_alias_name" {
  value = aws_kms_alias.hydrogen_dr_kek.name
}
