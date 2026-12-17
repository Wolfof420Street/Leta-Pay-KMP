import assert from "node:assert/strict";
import { createServer, request as httpRequest } from "node:http";
import type { AddressInfo } from "node:net";
import test from "node:test";
import express, { type Router } from "express";
import { createSidecarApp } from "../app";
import { errorHandler } from "../middleware/errorHandler";
import { internalOnly } from "../middleware/internalOnly";
import balanceRouter from "./balance";
import screenRouter from "./screen";
import stakeRouter from "./stake";
import swapRouter from "./swap";
import transferRouter from "./transfer";

const INTERNAL_TOKEN = "rm1-test-internal-token";

async function post(router: Router, path: string): Promise<{ status: number; body: Record<string, unknown> }> {
  const app = express();
  app.use(router);
  const server = createServer(app);
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address() as AddressInfo;

  try {
    return await new Promise<{ status: number; body: Record<string, unknown> }>((resolve, reject) => {
      const request = httpRequest(
        {
          hostname: "127.0.0.1",
          port: address.port,
          path,
          method: "POST",
          headers: { "content-type": "application/json" },
        },
        (response) => {
          let payload = "";
          response.setEncoding("utf8");
          response.on("data", (chunk: string) => {
            payload += chunk;
          });
          response.on("end", () => {
            try {
              resolve({ status: response.statusCode ?? 0, body: JSON.parse(payload) as Record<string, unknown> });
            } catch (error) {
              reject(error);
            }
          });
        },
      );
      request.on("error", reject);
      request.end("{}");
    });
  } finally {
    await new Promise<void>((resolve, reject) => {
      server.close((error) => error ? reject(error) : resolve());
    });
  }
}

function protectedSidecarApp() {
  const app = express();
  app.use(express.json());
  app.use(internalOnly);
  app.use("/agentkit/balance", balanceRouter);
  app.use("/agentkit/address", screenRouter);
  app.use(errorHandler);
  return app;
}

async function protectedRequest(
  method: "GET" | "POST",
  path: string,
  options: { token?: string; body?: Record<string, unknown> } = {},
): Promise<{ status: number; body: Record<string, unknown> }> {
  const app = protectedSidecarApp();
  const server = createServer(app);
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address() as AddressInfo;

  try {
    return await new Promise<{ status: number; body: Record<string, unknown> }>((resolve, reject) => {
      const payload = options.body === undefined ? undefined : JSON.stringify(options.body);
      const headers: Record<string, string> = {};
      if (options.token !== undefined) headers["x-internal-token"] = options.token;
      if (payload !== undefined) {
        headers["content-type"] = "application/json";
        headers["content-length"] = String(Buffer.byteLength(payload));
      }

      const request = httpRequest(
        { hostname: "127.0.0.1", port: address.port, path, method, headers },
        (response) => {
          let responsePayload = "";
          response.setEncoding("utf8");
          response.on("data", (chunk: string) => {
            responsePayload += chunk;
          });
          response.on("end", () => {
            try {
              resolve({
                status: response.statusCode ?? 0,
                body: JSON.parse(responsePayload) as Record<string, unknown>,
              });
            } catch (error) {
              reject(error);
            }
          });
        },
      );
      request.on("error", reject);
      request.end(payload);
    });
  } finally {
    await new Promise<void>((resolve, reject) => {
      server.close((error) => error ? reject(error) : resolve());
    });
  }
}

async function withInternalToken<T>(block: () => Promise<T>): Promise<T> {
  const previousToken = process.env.SIDECAR_INTERNAL_TOKEN;
  process.env.SIDECAR_INTERNAL_TOKEN = INTERNAL_TOKEN;
  try {
    return await block();
  } finally {
    if (previousToken === undefined) {
      delete process.env.SIDECAR_INTERNAL_TOKEN;
    } else {
      process.env.SIDECAR_INTERNAL_TOKEN = previousToken;
    }
  }
}

test("swap quote and construction endpoints fail closed without provider execution", async () => {
  for (const path of ["/quote", "/build"]) {
    const response = await post(swapRouter, path);
    assert.equal(response.status, 503);
    assert.equal(response.body.error, "TRANSACTION_CONSTRUCTION_UNAVAILABLE");
    assert.equal(response.body.success, undefined);
  }
});

test("transfer and stake construction endpoints fail closed", async () => {
  for (const router of [transferRouter, stakeRouter]) {
    const response = await post(router, "/build");
    assert.equal(response.status, 503);
    assert.equal(response.body.error, "TRANSACTION_CONSTRUCTION_UNAVAILABLE");
    assert.equal(response.body.calldata, undefined);
  }
});

test("balance endpoint reports unavailable without inventing an observation", async () => {
  const response = await withInternalToken(() =>
    protectedRequest(
      "GET",
      "/agentkit/balance/0x1111111111111111111111111111111111111111/base-mainnet",
      { token: INTERNAL_TOKEN },
    ),
  );

  assert.equal(response.status, 503);
  assert.deepEqual(response.body, { error: "BALANCE_UNAVAILABLE" });
  for (const field of ["success", "address", "networkId", "balances", "amount", "usdValue", "observedAt", "provider", "validated"]) {
    assert.equal((response.body as Record<string, unknown>)[field], undefined, `unexpected observation field: ${field}`);
  }
});

test("balance endpoint preserves address and network validation", async () => {
  const responses = await withInternalToken(async () => {
    const invalidAddress = await protectedRequest(
      "GET",
      "/agentkit/balance/not-an-address/base-mainnet",
      { token: INTERNAL_TOKEN },
    );
    const unsupportedNetwork = await protectedRequest(
      "GET",
      "/agentkit/balance/0x1111111111111111111111111111111111111111/unknown-network",
      { token: INTERNAL_TOKEN },
    );
    return { invalidAddress, unsupportedNetwork };
  });

  assert.equal(responses.invalidAddress.status, 400);
  assert.equal(responses.invalidAddress.body.error, "validation_error");
  assert.equal(responses.unsupportedNetwork.status, 400);
  assert.equal(responses.unsupportedNetwork.body.error, "validation_error");
});

test("screening endpoint reports unavailable instead of approving a valid address", async () => {
  const response = await withInternalToken(() =>
    protectedRequest("POST", "/agentkit/address/screen", {
      token: INTERNAL_TOKEN,
      body: { address: "0x1111111111111111111111111111111111111111" },
    }),
  );

  assert.equal(response.status, 503);
  assert.deepEqual(response.body, { error: "ADDRESS_SCREENING_UNAVAILABLE" });
  for (const field of ["success", "accepted", "reasons", "riskScore", "provider"]) {
    assert.equal((response.body as Record<string, unknown>)[field], undefined, `unexpected screening result field: ${field}`);
  }
  assert.notEqual(response.body.error, "SCREENING_CLEAR");
  assert.notEqual(response.body.error, "SCREENING_APPROVED");
});

test("screening endpoint preserves address-format validation", async () => {
  const response = await withInternalToken(() =>
    protectedRequest("POST", "/agentkit/address/screen", {
      token: INTERNAL_TOKEN,
      body: { address: "not-an-address" },
    }),
  );

  assert.equal(response.status, 400);
  assert.equal(response.body.error, "validation_error");
});

test("balance and screening endpoints remain protected by internal-only middleware", async () => {
  const responses = await withInternalToken(async () => {
    const balance = await protectedRequest(
      "GET",
      "/agentkit/balance/0x1111111111111111111111111111111111111111/base-mainnet",
    );
    const screening = await protectedRequest("POST", "/agentkit/address/screen", {
      body: { address: "0x1111111111111111111111111111111111111111" },
    });
    return { balance, screening };
  });

  assert.equal(responses.balance.status, 403);
  assert.equal(responses.screening.status, 403);
  assert.equal(responses.balance.body.error, "Forbidden");
  assert.equal(responses.screening.body.error, "Forbidden");
  assert.equal(JSON.stringify(responses.balance.body).includes(INTERNAL_TOKEN), false);
  assert.equal(JSON.stringify(responses.screening.body).includes(INTERNAL_TOKEN), false);
});

async function sidecarHealthRequest(
  isProcessHealthy: () => boolean = () => true,
): Promise<{ status: number; body: Record<string, unknown> }> {
  const app = createSidecarApp(isProcessHealthy);
  const server = createServer(app);
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address() as AddressInfo;

  try {
    return await new Promise<{ status: number; body: Record<string, unknown> }>((resolve, reject) => {
      const request = httpRequest(
        {
          hostname: "127.0.0.1",
          port: address.port,
          path: "/health",
          method: "GET",
          headers: { "x-internal-token": INTERNAL_TOKEN },
        },
        (response) => {
          let payload = "";
          response.setEncoding("utf8");
          response.on("data", (chunk: string) => {
            payload += chunk;
          });
          response.on("end", () => {
            try {
              resolve({
                status: response.statusCode ?? 0,
                body: JSON.parse(payload) as Record<string, unknown>,
              });
            } catch (error) {
              reject(error);
            }
          });
        },
      );
      request.on("error", reject);
      request.end();
    });
  } finally {
    await new Promise<void>((resolve, reject) => {
      server.close((error) => error ? reject(error) : resolve());
    });
  }
}

test("sidecar health returns 200 ok when required checks pass even with construction disabled", async () => {
  const previousMax = process.env.MAX_TRANSACTION_VALUE_ETH;
  process.env.MAX_TRANSACTION_VALUE_ETH = "10";
  try {
    const response = await withInternalToken(() => sidecarHealthRequest(() => true));
    assert.equal(response.status, 200);
    assert.equal(response.body.status, "ok");
    assert.deepEqual(response.body.checks, {
      internalAuth: true,
      maxTransactionValueEth: true,
      process: true,
    });
    assert.deepEqual(response.body.capabilities, {
      transactionConstructionAvailable: false,
    });
  } finally {
    if (previousMax === undefined) delete process.env.MAX_TRANSACTION_VALUE_ETH;
    else process.env.MAX_TRANSACTION_VALUE_ETH = previousMax;
  }
});

test("sidecar health returns 503 degraded when required guardrail config or process fails", async () => {
  const previousMax = process.env.MAX_TRANSACTION_VALUE_ETH;
  delete process.env.MAX_TRANSACTION_VALUE_ETH;
  try {
    const missingGuardrail = await withInternalToken(() => sidecarHealthRequest(() => true));
    assert.equal(missingGuardrail.status, 503);
    assert.equal(missingGuardrail.body.status, "degraded");

    process.env.MAX_TRANSACTION_VALUE_ETH = "10";
    const unhealthyProcess = await withInternalToken(() => sidecarHealthRequest(() => false));
    assert.equal(unhealthyProcess.status, 503);
    assert.equal(unhealthyProcess.body.status, "degraded");
  } finally {
    if (previousMax === undefined) delete process.env.MAX_TRANSACTION_VALUE_ETH;
    else process.env.MAX_TRANSACTION_VALUE_ETH = previousMax;
  }
});
