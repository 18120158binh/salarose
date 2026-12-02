import "server-only";

// Studio's only door to the ingestion modules that reach Postgres and Kafka. The modules live in shared
// for the ingest service, which cannot use server-only, so the guard sits here. ESLint refuses any other
// import of them in studio.
export { handleBatch } from "shared/ingestion/batchRoute";
export { publishBusinessEvents, publishPersonEvents } from "shared/ingestion/businessEventProducer";
