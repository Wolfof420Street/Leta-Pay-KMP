import express, { type Express } from "express";
import { errorHandler } from "./middleware/errorHandler";
import { internalOnly } from "./middleware/internalOnly";
import balanceRouter from "./routes/balance";
import gasRouter from "./routes/gas";
import screenRouter from "./routes/screen";
import stakeRouter from "./routes/stake";
import swapRouter from "./routes/swap";
import transferRouter from "./routes/transfer";
import { readMaxTransactionValue } from "./transactionGuard";

export function createSidecarApp(isProcessHealthy: () => boolean = () => true): Express {
  const app = express();

  app.use(express.json());
  app.use(internalOnly);

  app.use("/agentkit/transfer", transferRouter);
  app.use("/agentkit/swap", swapRouter);
  app.use("/agentkit/stake", stakeRouter);
  app.use("/agentkit/gas", gasRouter);
  app.use("/agentkit/balance", balanceRouter);
  app.use("/agentkit/address", screenRouter);

  app.get("/health", async (_req, res) => {
    const checks = {
      internalAuth: Boolean(process.env.SIDECAR_INTERNAL_TOKEN || process.env.SIDECAR_SECRET),
      maxTransactionValueEth: false,
      process: isProcessHealthy(),
    };
    const capabilities = {
      transactionConstructionAvailable: false,
    };

    try {
      readMaxTransactionValue();
      checks.maxTransactionValueEth = true;
    } catch {
      checks.maxTransactionValueEth = false;
    }

    // Readiness depends on required process, auth, and guardrail config—not disabled construction capabilities.
    const ok = checks.internalAuth && checks.maxTransactionValueEth && checks.process;
    res.status(ok ? 200 : 503).json({
      status: ok ? "ok" : "degraded",
      checks,
      capabilities,
    });
  });

  app.use(errorHandler);
  return app;
}
