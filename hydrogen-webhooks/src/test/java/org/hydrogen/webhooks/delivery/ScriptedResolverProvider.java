package org.hydrogen.webhooks.delivery;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * JVM-wide resolver for tests (registered through {@code META-INF/services}). Names ending in {@code .pinning.test}
 * answer from a per-test script and are counted; every other name goes to the built-in resolver. The test task sets
 * {@code sun.net.inetaddr.ttl=0}, so every {@code InetAddress} lookup reaches this provider: a re-resolution by the
 * HTTP client is visible as a second lookup, the way a DNS-rebinding attacker would see it.
 */
public final class ScriptedResolverProvider extends InetAddressResolverProvider {

    private static final Map<String, Deque<List<InetAddress>>> SCRIPTS = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> LOOKUPS = new ConcurrentHashMap<>();

    /** Each lookup of {@code host} takes the next answer; the last answer repeats. */
    @SafeVarargs
    static void script(String host, List<InetAddress>... answers) {
        SCRIPTS.put(host, new ArrayDeque<>(List.of(answers)));
        LOOKUPS.put(host, new AtomicInteger());
    }

    static int lookups(String host) {
        AtomicInteger count = LOOKUPS.get(host);
        return count == null ? 0 : count.get();
    }

    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver builtin = configuration.builtinResolver();
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                if (!host.endsWith(".pinning.test")) {
                    return builtin.lookupByName(host, policy);
                }
                LOOKUPS.computeIfAbsent(host, h -> new AtomicInteger()).incrementAndGet();
                Deque<List<InetAddress>> script = SCRIPTS.get(host);
                if (script == null || script.isEmpty()) {
                    throw new UnknownHostException(host);
                }
                synchronized (script) {
                    List<InetAddress> answer = script.size() > 1 ? script.removeFirst() : script.peekFirst();
                    return answer.stream();
                }
            }

            @Override
            public String lookupByAddress(byte[] addr) throws UnknownHostException {
                return builtin.lookupByAddress(addr);
            }
        };
    }

    @Override
    public String name() {
        return "hydrogen-webhooks-scripted-test-resolver";
    }
}
