// Karma runs Mocha in the browser and passes it `client.mocha`; the Gradle plugin's `useMocha { timeout }` reaches Node only.
config.set({
    client: {
        mocha: {
            timeout: 120000
        }
    }
});
