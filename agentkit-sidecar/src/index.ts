import "dotenv/config";
import { createSidecarApp } from "./app";
import { logger } from "./logger";

if (!process.env.SIDECAR_INTERNAL_TOKEN && !process.env.SIDECAR_SECRET) {
  throw new Error("SIDECAR_INTERNAL_TOKEN or SIDECAR_SECRET env var is required");
}

let sidecarHealthy = true;
const app = createSidecarApp(() => sidecarHealthy);

const PORT = Number(process.env.PORT ?? 3100);
process.on("unhandledRejection", (reason: unknown) => {
  sidecarHealthy = false;
  const message = reason instanceof Error ? reason.message : String(reason);
  logger.error({ reason: message }, "Unhandled rejection");
});
process.on("uncaughtException", (error) => {
  sidecarHealthy = false;
  logger.error({ name: error.name, message: error.message }, "Uncaught exception");
});
app.listen(PORT, () => {
  logger.info({ port: PORT }, "AgentKit sidecar listening");
});
