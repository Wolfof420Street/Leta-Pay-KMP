import { Router } from "express";
import { z } from "zod";

const router = Router();

const ParamsSchema = z.object({
  address: z.string().regex(/^0x[a-fA-F0-9]{40}$/),
  network: z.enum(["ethereum-mainnet", "polygon-mainnet", "base-mainnet"]),
});

router.get("/:address/:network", async (req, res, next) => {
  try {
    ParamsSchema.parse(req.params);
    res.status(503).json({ error: "BALANCE_UNAVAILABLE" });
  } catch (err) {
    next(err);
  }
});

export default router;
