import { Router } from "express";
import { z } from "zod";

const router = Router();

const ScreenSchema = z.object({
  address: z.string().regex(/^0x[a-fA-F0-9]{40}$/),
});

router.post("/screen", async (req, res, next) => {
  try {
    ScreenSchema.parse(req.body);
    res.status(503).json({ error: "ADDRESS_SCREENING_UNAVAILABLE" });
  } catch (err) {
    next(err);
  }
});

export default router;
