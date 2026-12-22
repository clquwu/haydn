import { defineConfig } from 'mobilewright';

export default defineConfig({
  platform: 'android',
  bundleId: 'chat.haydn.app',
  testDir: 'tests',
  // The `phones` fixture launches both apps itself. Without this, one phone restarts between tests.
  autoAppLaunch: false,
  // Both phones belong to one worker. The tests build on each other, so stop at the first failure.
  workers: 1,
  maxFailures: 1,
  timeout: 90_000,
});
