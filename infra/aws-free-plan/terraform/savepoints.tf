# The Flink jobs' savepoints, in a versioned bucket of their own (REC-FR-04). Checkpoints and HA metadata stay under
# flink/ in the main bucket, which stays unversioned for the import drop zone (DIM-NFR-08, REC-FR-11).
module "savepoint_bucket" {
  source = "./modules/savepoint-bucket"
  bucket = local.savepoint_bucket
}
