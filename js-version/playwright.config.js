// @ts-check
const { defineConfig } = require('@playwright/test');

module.exports = defineConfig({
  testDir: '.',
  testMatch: /.*\.spec\.js/,
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 10 * 60 * 1000, // 10 menit (cukup untuk login manual Ch01 / menahan browser untuk screenshot)
  reporter: [['list']],
  use: {
    channel: 'chrome',
    headless: false,
    viewport: null,
    launchOptions: {
      args: ['--start-maximized', '--disable-notifications']
    },
    actionTimeout: 15_000,
    navigationTimeout: 30_000
  }
});
