# Hydrogen SIS — AWS KMS Customer Managed Key (CMK) for hydrogen-dr Envelope KEK & RDS TDE
# Enforces automatic key rotation and strict least-privilege key policy.

data "aws_caller_identity" "current" {}
data "aws_region" "current" {}

data "aws_iam_policy_document" "kms_policy" {
  statement {
    sid       = "EnableAccountRootAdministration"
    effect    = "Allow"
    actions   = ["kms:*"]
    resources = ["*"]

    principals {
      type        = "AWS"
      identifiers = ["arn:aws:iam::${data.aws_caller_identity.current.account_id}:root"]
    }
  }

  statement {
    sid    = "AllowCloudWatchLogsEncryption"
    effect = "Allow"
    actions = [
      "kms:Encrypt*",
      "kms:Decrypt*",
      "kms:ReEncrypt*",
      "kms:GenerateDataKey*",
      "kms:Describe*"
    ]
    resources = ["*"]

    principals {
      type        = "Service"
      identifiers = ["logs.${data.aws_region.current.name}.amazonaws.com"]
    }

    condition {
      test     = "ArnLike"
      variable = "kms:EncryptionContext:aws:logs:arn"
      values   = ["arn:aws:logs:${data.aws_region.current.name}:${data.aws_caller_identity.current.account_id}:log-group:/ecs/${var.name_prefix}*"]
    }
  }
}

resource "aws_kms_key" "hydrogen_dr_kek" {
  description             = "Hydrogen SIS hydrogen-dr envelope KEK, RDS SQL Server TDE, and CloudWatch Logs CMK"
  deletion_window_in_days = 30
  enable_key_rotation     = true
  rotation_period_in_days = var.rotation_period_in_days
  multi_region            = var.enable_multi_region
  policy                  = data.aws_iam_policy_document.kms_policy.json

  tags = merge(var.tags, {
    Name    = "${var.name_prefix}-hydrogen-dr-kek"
    Purpose = "hydrogen-dr-envelope-kek"
  })
}

resource "aws_kms_alias" "hydrogen_dr_kek" {
  name          = "alias/${var.name_prefix}-hydrogen-dr-kek"
  target_key_id = aws_kms_key.hydrogen_dr_kek.key_id
}
