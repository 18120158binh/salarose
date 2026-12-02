import { defineConfig, globalIgnores } from "eslint/config";
import nextVitals from "eslint-config-next/core-web-vitals";
import nextTs from "eslint-config-next/typescript";

const eslintConfig = defineConfig([
  ...nextVitals,
  ...nextTs,
  // Override default ignores of eslint-config-next.
  globalIgnores([
    // Default ignores of eslint-config-next:
    ".next/**",
    "out/**",
    "build/**",
    "next-env.d.ts",
  ]),
  // The ingestion and batch API modules in shared reach Postgres, Kafka, and S3, and carry no server-only
  // guard, because the ingest service imports them too. Studio reaches them only through the two guarded
  // modules below, so a client component cannot pull them into a browser bundle.
  {
    files: ["**/*.{ts,tsx}"],
    ignores: [
      "src/features/data-ingestion/model/apiServer.ts",
      "src/features/data-import/model/importApiServer.ts",
      "**/__tests__/**",
    ],
    rules: {
      "no-restricted-imports": [
        "error",
        {
          paths: [
            "shared/ingestion/batchRoute",
            "shared/ingestion/businessEventProducer",
            "shared/ingestion/sourceKeyAuth",
            "shared/import/importApi",
            "shared/import/importRuns",
            "shared/import/dropZone",
          ].map((name) => ({
            name,
            message: "Import it through the server-only modules apiServer.ts or importApiServer.ts.",
          })),
        },
      ],
    },
  },
]);

export default eslintConfig;
