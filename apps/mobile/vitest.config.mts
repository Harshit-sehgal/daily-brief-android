import { fileURLToPath } from "node:url";

import { defineConfig } from "vitest/config";

/** The same "@/" the app and its type check use, so a test can load a whole screen. */
export default defineConfig({
  resolve: { alias: { "@": fileURLToPath(new URL("./src", import.meta.url)) } },
});
