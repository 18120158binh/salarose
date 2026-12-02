variable "bucket" {
  description = "The name of the bucket that holds the Flink jobs' savepoints, and nothing else."
  type        = string
}

resource "aws_s3_bucket" "this" {
  bucket = var.bucket
}

resource "aws_s3_bucket_public_access_block" "this" {
  bucket                  = aws_s3_bucket.this.id
  block_public_acls       = true
  ignore_public_acls      = true
  block_public_policy     = true
  restrict_public_buckets = true
}

# A deleted or overwritten savepoint stays restorable as a noncurrent version (REC-FR-04). The drop zone lives in the
# other bucket, which stays unversioned (DIM-NFR-08, REC-FR-11).
resource "aws_s3_bucket_versioning" "this" {
  bucket = aws_s3_bucket.this.id
  versioning_configuration {
    status = "Enabled"
  }
}

# Only noncurrent versions expire, 7 days after they become noncurrent (REC-FR-04). S3 never expires a current
# savepoint: the one a job restores from may be older than 7 days.
resource "aws_s3_bucket_lifecycle_configuration" "this" {
  bucket     = aws_s3_bucket.this.id
  depends_on = [aws_s3_bucket_versioning.this]

  rule {
    id     = "savepoints-noncurrent-7d"
    status = "Enabled"
    filter {}
    noncurrent_version_expiration {
      noncurrent_days = 7
    }
  }
}
