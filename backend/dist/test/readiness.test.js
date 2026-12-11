import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
const isolatedStorageDir = fs.mkdtempSync(path.join(os.tmpdir(), "avenra-readiness-test-"));
process.env.AVENRA_CATALOG_CACHE_DIR = path.join(isolatedStorageDir, "catalog");
process.env.AVENRA_AUTH_STORAGE_DIR = path.join(isolatedStorageDir, "auth");
process.env.AVENRA_CHECKOUT_STORAGE_DIR = path.join(isolatedStorageDir, "checkout");
const [{ createApp }, { CatalogService }] = await Promise.all([
    import("../app.js"),
    import("../services/catalogService.js"),
]);
const catalogData = {
    banners: [],
    categories: [{ id: "cat-1", name: "Category", imageUrl: "", subcategories: [] }],
    products: [{
            id: "prod-1", title: "Product", description: "Description", price: 1,
            imageUrl: "", galleryImages: [], rating: 0, reviewCount: 0,
            categoryId: "cat-1", isAvailable: true, availableQuantity: 1,
        }],
};
function makeStorage() {
    return {
        saveCacheSnapshot: () => undefined,
        loadCacheSnapshot: () => null,
        loadSeedData: () => catalogData,
    };
}
function makeService(fetchNormalizedData) {
    return new CatalogService({ name: "test-provider", fetchNormalizedData }, makeStorage());
}
async function withServer(service, run) {
    const server = createApp(service).listen(0);
    await new Promise((resolve) => server.once("listening", resolve));
    const address = server.address();
    if (!address || typeof address === "string")
        throw new Error("Test server did not bind a TCP port");
    try {
        return await run(`http://127.0.0.1:${address.port}`);
    }
    finally {
        await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()));
    }
}
async function runReadinessTests() {
    console.log("--- Starting readiness and initialization tests ---");
    let finishLoad;
    let loadCount = 0;
    const pendingService = makeService(() => {
        loadCount += 1;
        return new Promise((resolve) => { finishLoad = resolve; });
    });
    await withServer(pendingService, async (baseUrl) => {
        const idle = await fetch(`${baseUrl}/ready`);
        assert.equal(idle.status, 503);
        assert.deepEqual(await idle.json(), { status: "starting" });
        assert.equal(idle.headers.get("retry-after"), "5");
        const first = pendingService.initialize();
        const second = pendingService.initialize();
        assert.equal(first, second, "concurrent callers should receive the shared promise");
        assert.equal(loadCount, 1);
        const starting = await fetch(`${baseUrl}/ready`);
        assert.equal(starting.status, 503);
        assert.deepEqual(await starting.json(), { status: "starting" });
        const health = await fetch(`${baseUrl}/v1/health`);
        assert.equal(health.status, 200);
        assert.deepEqual(await health.json(), { status: "ok" });
        finishLoad(null);
        await first;
        const ready = await fetch(`${baseUrl}/ready`);
        assert.equal(ready.status, 200);
        const readyBody = await ready.json();
        assert.equal(readyBody.status, "ready");
        assert.equal(readyBody.catalog.totalProducts, 1);
        assert.equal(readyBody.catalog.totalCategories, 1);
    });
    console.log("  PASSED: readiness transitions, health stays unconditional, initialization deduplicates");
    const failedService = makeService(async () => { throw new Error("provider failed"); });
    await assert.rejects(failedService.initialize(), /provider failed/);
    await withServer(failedService, async (baseUrl) => {
        const response = await fetch(`${baseUrl}/ready`);
        assert.equal(response.status, 503);
        assert.deepEqual(await response.json(), { status: "unavailable" });
        assert.equal(response.headers.get("retry-after"), "5");
    });
    console.log("  PASSED: failed initialization reports unavailable");
    fs.rmSync(isolatedStorageDir, { recursive: true, force: true });
    console.log("--- Readiness tests passed: 2 scenarios ---");
}
runReadinessTests().catch((error) => {
    console.error(error);
    fs.rmSync(isolatedStorageDir, { recursive: true, force: true });
    process.exitCode = 1;
});
