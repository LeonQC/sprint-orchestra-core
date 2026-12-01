# Where Prometheus alerts go on AWS: Alertmanager (a sidecar in the Prometheus pod) publishes to this
# SNS topic, and SNS emails every confirmed subscriber.
#
# In base, not runtime, so the subscription survives `down`/`up`: SNS asks the address to confirm
# once, and a new subscription would ask again on every `up`. The default address is a placeholder
# (example.com never receives mail), so until it's changed the subscription just stays "pending
# confirmation" and alerts are published but not delivered.

variable "alert_email" {
  type        = string
  default     = "oncall@example.com"
  description = "Where alert emails go. SNS sends it a confirmation link first."
}

resource "aws_sns_topic" "alerts" {
  # Fixed name: infra/runtime/irsa.tf builds the ARN from it.
  name = "orchestra-alerts"
}

resource "aws_sns_topic_subscription" "alerts_email" {
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = var.alert_email
}
