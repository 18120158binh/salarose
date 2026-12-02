# Checks the savepoint bucket against REC-FR-04 with a mocked provider, so no AWS credentials are needed.
# Run from this module: `terraform init && terraform test`.

mock_provider "aws" {}

variables {
  bucket = "test-savepoints"
}

run "savepoint_bucket" {
  command = plan

  assert {
    condition     = output.versioning == "Enabled"
    error_message = "The savepoint bucket must keep versions (REC-FR-04)."
  }

  assert {
    condition     = output.rules["savepoints-noncurrent-7d"].enabled && output.rules["savepoints-noncurrent-7d"].noncurrent_days == 7
    error_message = "Noncurrent savepoint versions must expire 7 days after they become noncurrent (REC-FR-04)."
  }

  assert {
    condition     = alltrue([for r in output.rules : r.expiration_days == null])
    error_message = "No rule may expire a current savepoint (REC-FR-04)."
  }
}
