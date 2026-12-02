// The browser tests of the app's screens (REFACTORING.md 4.6).
// 1. The app's Compose resources (strings, fonts): Karma serves them where the app fetches them, `./composeResources/…`
//    next to the test page. The directory comes from the test task (composeApp/build.gradle.kts).
const resources = process.env.COMPOSE_TEST_RESOURCES;
if (resources) {
    config.files.push({ pattern: resources + "/composeResources/**", included: false, served: true, watched: false });
    config.proxies = Object.assign({}, config.proxies, { "/composeResources/": "/absolute" + resources + "/composeResources/" });
}
// 2. A screen test waits for those resources and for the app's own work on the browser's loop: longer than Mocha's 2 s.
//    Up to six waits of 10 s in one test.
config.client = Object.assign({}, config.client, { mocha: Object.assign({}, (config.client || {}).mocha, { timeout: 60000 }) });
// 3. English strings whatever the machine's language: the tests assert on them.
Object.values(config.customLaunchers || {}).forEach(launcher => { launcher.flags = (launcher.flags || []).concat("--lang=en-US"); });
// 5 is at the end of this file.
// 4. End-to-end specs (-Pe2e, see LOCAL_DEVELOPMENT.md). The page reads the local server's address from Karma's client
//    config (window.__karma__.config). Without it the specs are skipped. A whole scenario needs more time than a smoke
//    test. KAPELUSZ_E2E_SPEC names the one spec to run (-Pe2e.spec).
const e2eApi = process.env.KAPELUSZ_E2E_API;
if (e2eApi) {
    const e2e = { kapeluszE2eApi: e2eApi, kapeluszE2eSpec: process.env.KAPELUSZ_E2E_SPEC || null };
    config.client = Object.assign({}, config.client, e2e, { mocha: Object.assign({}, config.client.mocha, { timeout: 300000 }) });
    // A step may wait 30 s and say nothing. Karma gives up on a silent browser after 30 s. Give it more time.
    config.browserNoActivityTimeout = 600000;
}
// 5. `--tests` (the IDE's gutter icon uses it). Kotest's Gradle plugin puts the names into KOTEST_INCLUDE_PATTERN.
//    Kotest reads that variable from its own process. A browser page has no process, so Karma hands the names over
//    in its client config. OneSpecFilter.kt reads them there.
const includePattern = process.env.KOTEST_INCLUDE_PATTERN;
if (includePattern) config.client = Object.assign({}, config.client, { kotestIncludePattern: includePattern });
