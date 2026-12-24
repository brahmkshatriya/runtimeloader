package dev.brahmkshatriya.runtimeloader.fixture

@Suppress("unused")
public class GreetingExtensionImpl : GreetingExtension {
    override fun greet(name: String): String = "runtime hello, $name"

    override fun incrementHostCounter(): Int {
        FixtureHostState.counter += 7
        return FixtureHostState.counter
    }
}
