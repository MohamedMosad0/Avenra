import express from "express";
import cors from "cors";
import path from "path";
import { fileURLToPath } from "url";
import { v1Router } from "./routes/v1Routes.js";
import { sendError } from "./utils/error.js";
import { config } from "./config/index.js";
import { catalogService as defaultCatalogService } from "./services/catalogService.js";
const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
export function createApp(catalog = defaultCatalogService) {
    const app = express();
    app.get("/ready", (_req, res) => {
        const state = catalog.getInitializationState();
        if (catalog.isReady()) {
            res.status(200).json({ status: "ready", catalog: catalog.getCatalogSummary() });
            return;
        }
        res.setHeader("Retry-After", "5");
        if (state === "failed" || state === "ready") {
            res.status(503).json({ status: "unavailable" });
            return;
        }
        res.status(503).json({ status: "starting" });
    });
    app.use(cors({
        origin: config.allowedOrigins,
        methods: ["GET", "POST", "OPTIONS"],
        allowedHeaders: ["Content-Type", "Authorization", "Idempotency-Key"],
    }));
    app.use(express.json());
    // Serve static assets from public/assets
    const publicAssetsPath = path.resolve(__dirname, "..", "public", "assets");
    app.use("/assets", express.static(publicAssetsPath));
    // Mount approved API v1 router
    app.use("/v1", v1Router);
    // 404 handler for undefined routes
    app.use((req, res) => {
        sendError(res, 404, "PRODUCT_NOT_FOUND", `Endpoint '${req.method} ${req.path}' not found.`);
    });
    return app;
}
