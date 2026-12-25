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
  // Reading the screen and typing take much longer on an older Android.
  timeout: process.env.HAYDN_PHONE_A ? 300_000 : 90_000,
});
