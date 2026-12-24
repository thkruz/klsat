import { defineConfig } from 'vitest/config';

/** Some tests fly a craft for a whole day, which takes ten seconds or more. */
export default defineConfig({ test: { testTimeout: 60_000 } });
