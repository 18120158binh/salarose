output "arn" {
  value = aws_s3_bucket.this.arn
}

output "bucket" {
  value = aws_s3_bucket.this.bucket
}

output "versioning" {
  description = "The bucket's versioning status."
  value       = aws_s3_bucket_versioning.this.versioning_configuration[0].status
}

output "rules" {
  description = "Each rule by its id: whether it is on, and after how many days it expires current and noncurrent objects."
  value = {
    for r in aws_s3_bucket_lifecycle_configuration.this.rule : r.id => {
      enabled         = r.status == "Enabled"
      expiration_days = try(r.expiration[0].days, null)
      noncurrent_days = try(r.noncurrent_version_expiration[0].noncurrent_days, null)
    }
  }
}
