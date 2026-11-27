import { Router } from "express";

const router = Router();

router.post("/quote", (_req, res) => {
  res.status(503).json({ error: "TRANSACTION_CONSTRUCTION_UNAVAILABLE" });
});

router.post("/build", (_req, res) => {
  res.status(503).json({ error: "TRANSACTION_CONSTRUCTION_UNAVAILABLE" });
});

export default router;
