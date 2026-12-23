variable "name_prefix" {
  type = string
}

variable "enable_multi_region" {
  type    = bool
  default = false
}

variable "rotation_period_in_days" {
  type    = number
  default = 90
}

variable "tags" {
  type    = map(string)
  default = {}
}
