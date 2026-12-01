package io.runcycles.events.transport.webhook;

import static io.runcycles.events.logging.LogSanitizer.safe;

import io.runcycles.events.model.WebhookSecurityConfig;
import io.runcycles.events.repository.WebhookSecurityConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Delivery-time SSRF guard. Re-validates the subscription URL against the
 * CURRENT admin webhook-security config immediately before each outbound
 * POST. Admin-side validation runs only at subscription create/update,
 * which leaves three gaps closed here:
 *
 * <ul>
 *   <li>DNS rebinding / target drift: the hostname's resolution can change
 *       between subscription creation and delivery.</li>
 *   <li>Config tightened after creation: blocking a CIDR or revoking
 *       {@code allow_http} now applies to EXISTING subscriptions at their
 *       next delivery, not just to new ones.</li>
 *   <li>Legacy subscriptions created before admin-side validation
 *       existed.</li>
 * </ul>
 *
 * <p>Wire-policy semantics follow the admin plane's {@code WebhookUrlValidator}
 * (same config key and CIDR matching, including IPv4-mapped IPv6).
 * This delivery-side parser is deliberately stricter for malformed CIDRs:
 * an indeterminate blocklist is rejected rather than partially ignored.
 *
 * <p>The transport uses the approved addresses from this check for the connection.
 * TLS and the Host header still use the subscription hostname.
 *
 * <p>Returns a violation reason string, or {@code null} when the URL is
 * allowed. An unresolvable host raises a retryable failure before transport.
 * A config read/parse failure propagates as
 * {@link IllegalStateException} from the repository — an INDETERMINATE
 * policy is deliberately not converted into either an allow or a block;
 * the caller retries the delivery once the config is readable.
 */
@Component
public class WebhookUrlGuard {

    private static final Logger LOG = LoggerFactory.getLogger(WebhookUrlGuard.class);
    private static final List<CidrRange> BASELINE_BLOCKED_RANGES = List.of(
            "0.0.0.0/8", "127.0.0.0/8", "::1/128", "10.0.0.0/8", "172.16.0.0/12",
            "192.168.0.0/16", "169.254.0.0/16", "fe80::/10", "fc00::/7",
            "100.64.0.0/10", "64:ff9b::/96", "64:ff9b:1::/48", "2002::/16", "::/96")
            .stream()
            .map(CidrRange::parse)
            .toList();

    private final WebhookSecurityConfigRepository configRepository;
    private final boolean allowPrivateNetworks;

    public WebhookUrlGuard(
            WebhookSecurityConfigRepository configRepository,
            @Value("${webhook.url-guard.allow-private-networks:false}") boolean allowPrivateNetworks) {
        this.configRepository = configRepository;
        this.allowPrivateNetworks = allowPrivateNetworks;
        if (allowPrivateNetworks) {
            LOG.warn("SECURITY WARNING: webhook URL guard baseline private-network denylist is DISABLED; "
                    + "webhook.url-guard.allow-private-networks=true is for local/development use only");
        }
    }

    /** @return violation reason, or {@code null} when the URL passes the current config. */
    public String check(String url) {
        return check(url, new ArrayList<>());
    }

    public String check(String url, List<InetAddress> approved) {
        if (url == null || url.isBlank()) {
            return "URL is required";
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception e) {
            return "Malformed URL";
        }
        WebhookSecurityConfig config = configRepository.get();
        String scheme = uri.getScheme();
        boolean isHttps = "https".equalsIgnoreCase(scheme);
        boolean isHttp = "http".equalsIgnoreCase(scheme);
        if (!Boolean.TRUE.equals(config.getAllowHttp()) && !isHttps) {
            return "HTTPS required";
        }
        if (!isHttps && !isHttp) {
            return "Only HTTP(S) URLs are allowed";
        }
        String host = uri.getHost();
        if (host == null) {
            return "No host in URL";
        }
        List<CidrRange> blockedRanges = new ArrayList<>();
        if (!allowPrivateNetworks) {
            blockedRanges.addAll(BASELINE_BLOCKED_RANGES);
        }
        // Admin-authored CIDRs are always additive to the built-in baseline.
        // The local/dev escape hatch disables only the baseline, not admin policy.
        blockedRanges.addAll(parseCidrRanges(config.getBlockedCidrRanges()));
        List<String> patterns = config.getAllowedUrlPatterns();
        if (patterns != null && !patterns.isEmpty()) {
            boolean matched = patterns.stream().anyMatch(p -> matchesGlob(url, p));
            if (!matched) {
                return "URL does not match any allowed pattern";
            }
        }
        try {
            // Use the transport's canonical hostname, including its spelling of IP literals.
            String connectionHost = okhttp3.HttpUrl.get(url).host();
            InetAddress[] addresses = InetAddress.getAllByName(connectionHost);
            for (InetAddress addr : addresses) {
                // The unspecified address is never a valid remote webhook
                // destination. Enforce this semantic invariant even if a
                // stored config accidentally omits ::/128 or 0.0.0.0/32.
                if (addr.isAnyLocalAddress()) {
                    return "Resolves to unspecified IP: " + addr.getHostAddress();
                }
                for (CidrRange range : blockedRanges) {
                    if (range.contains(addr)) {
                        return "Resolves to blocked IP: " + addr.getHostAddress();
                    }
                }
            }
            approved.addAll(List.of(addresses));
        } catch (IllegalArgumentException malformed) {
            return "Malformed URL";
        } catch (UnknownHostException e) {
            throw new HostResolutionException(e);
        }
        return null;
    }

    public static final class HostResolutionException extends RuntimeException {
        public HostResolutionException(UnknownHostException cause) {
            super("Webhook hostname could not be resolved", cause);
        }
    }

    private List<CidrRange> parseCidrRanges(List<String> cidrStrings) {
        if (cidrStrings == null || cidrStrings.isEmpty()) {
            return List.of();
        }
        List<CidrRange> ranges = new ArrayList<>(cidrStrings.size());
        for (String cidr : cidrStrings) {
            if (cidr == null || cidr.isBlank()) {
                throw new IllegalStateException("blocked_cidr_ranges contains a blank entry");
            }
            CidrRange parsed = CidrRange.parse(cidr);
            if (parsed == null) {
                // A malformed blocklist is an indeterminate security policy,
                // never permission to silently ignore part of the policy.
                throw new IllegalStateException("blocked_cidr_ranges contains invalid CIDR: " + safe(cidr));
            }
            ranges.add(parsed);
        }
        return ranges;
    }

    static class CidrRange {
        private final byte[] network;
        private final int prefixLength;
        private final boolean isIpv4;

        CidrRange(byte[] network, int prefixLength, boolean isIpv4) {
            this.network = network;
            this.prefixLength = prefixLength;
            this.isIpv4 = isIpv4;
        }

        static CidrRange parse(String cidr) {
            try {
                String[] parts = cidr.split("/", -1);
                if (parts.length > 2 || parts[0].isBlank()
                        || (parts.length == 2 && parts[1].isBlank())) {
                    return null;
                }
                InetAddress addr = parseAddressLiteral(parts[0]);
                int maxPrefix = addr.getAddress().length * 8;
                if (parts.length == 2 && !parts[1].chars().allMatch(Character::isDigit)) {
                    return null;
                }
                int prefix = parts.length > 1 ? Integer.parseInt(parts[1]) : maxPrefix;
                if (prefix > maxPrefix) {
                    LOG.warn("Invalid webhook CIDR config rejected: config_field=blocked_cidr_ranges cidr={} prefix_length={} max_prefix_length={}",
                        safe(cidr), prefix, maxPrefix);
                    return null;
                }
                return new CidrRange(addr.getAddress(), prefix, addr instanceof Inet4Address);
            } catch (Exception e) {
                LOG.warn("Invalid webhook CIDR config rejected: config_field=blocked_cidr_ranges cidr={} exception_class={} error={}",
                    safe(cidr), e.getClass().getSimpleName(), safe(e.getMessage()));
                return null;
            }
        }

        private static InetAddress parseAddressLiteral(String value) throws UnknownHostException {
            if (value.indexOf(':') >= 0) {
                // A colon distinguishes an IPv6 literal from a DNS hostname.
                // Zone identifiers are inappropriate in a portable CIDR policy.
                if (value.indexOf('%') >= 0 || !value.matches("[0-9A-Fa-f:.]+")) {
                    throw new UnknownHostException("not an IPv6 address literal");
                }
                return InetAddress.getByName(value);
            }
            String[] octets = value.split("\\.", -1);
            if (octets.length != 4) {
                throw new UnknownHostException("not an IP address literal");
            }
            byte[] bytes = new byte[4];
            for (int i = 0; i < octets.length; i++) {
                if (octets[i].isEmpty() || !octets[i].chars().allMatch(Character::isDigit)) {
                    throw new UnknownHostException("not an IPv4 address literal");
                }
                int parsed = Integer.parseInt(octets[i]);
                if (parsed > 255) {
                    throw new UnknownHostException("IPv4 octet out of range");
                }
                bytes[i] = (byte) parsed;
            }
            return InetAddress.getByAddress(bytes);
        }

        boolean contains(InetAddress address) {
            byte[] addrBytes = address.getAddress();
            // Handle IPv4-mapped IPv6 addresses (::ffff:x.x.x.x) against IPv4 CIDR ranges
            if (isIpv4 && address instanceof Inet6Address) {
                if (isIpv4Mapped(addrBytes)) {
                    addrBytes = new byte[] { addrBytes[12], addrBytes[13], addrBytes[14], addrBytes[15] };
                } else {
                    return false;
                }
            }
            if (addrBytes.length != network.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            int remainingBits = prefixLength % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (addrBytes[i] != network[i]) {
                    return false;
                }
            }
            if (remainingBits > 0) {
                int mask = (0xFF << (8 - remainingBits)) & 0xFF;
                if ((addrBytes[fullBytes] & mask) != (network[fullBytes] & mask)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean isIpv4Mapped(byte[] ipv6Bytes) {
            // ::ffff:x.x.x.x — bytes 0-9 are 0, bytes 10-11 are 0xFF
            for (int i = 0; i < 10; i++) {
                if (ipv6Bytes[i] != 0) return false;
            }
            return ipv6Bytes[10] == (byte) 0xFF && ipv6Bytes[11] == (byte) 0xFF;
        }
    }

    // The rule authority may contain wildcards, so URI.getHost() cannot parse it directly.
    private static final Pattern RULE_AUTHORITY = Pattern.compile("(\\[[0-9a-fA-F:.]+\\]|[^:@\\[\\]]+)(?::([0-9*]+))?");
    private static final Pattern RULE_SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*|\\*)://");

    /**
     * Admin-compatible allowlist glob, evaluated per URL component so a wildcard
     * can never move the effective host. The host is compared in its ASCII
     * (punycode) form; a host {@code *} matches within the host only. A path
     * {@code *} matches across path segments, and a pattern whose path ends in
     * {@code *} without its own query or fragment also accepts any query and
     * fragment, as admin's whole-URL glob does. A pattern without a scheme, or
     * with {@code *://}, matches either web scheme.
     */
    boolean matchesGlob(String url, String pattern) {
        if (pattern == null || pattern.isBlank()) return false;
        try {
            var target = okhttp3.HttpUrl.get(url).uri();
            if (target.getRawUserInfo() != null) return false;
            var scheme = RULE_SCHEME.matcher(pattern);
            String remainder = pattern;
            if (scheme.find()) {
                String ruleScheme = scheme.group(1);
                if (!"*".equals(ruleScheme) && !target.getScheme().equalsIgnoreCase(ruleScheme)) return false;
                remainder = pattern.substring(scheme.end());
            }
            URI rule = URI.create(target.getScheme() + "://" + remainder);
            if (rule.getRawAuthority() == null) return false;
            var authority = RULE_AUTHORITY.matcher(rule.getRawAuthority());
            if (!authority.matches()) return false;
            String hostPattern = asciiHostPattern(authority.group(1));
            int defaultPort = okhttp3.HttpUrl.defaultPort(target.getScheme());
            int port = target.getPort() == -1 ? defaultPort : target.getPort();
            String portPattern = authority.group(2) == null ? Integer.toString(defaultPort) : authority.group(2);
            String path = rule.getRawPath().isEmpty() ? "/" : rule.getRawPath();
            // Admin's "https://host/*" also accepts "?query" and "#fragment" after the path.
            boolean openTail = path.endsWith("*");
            String queryPattern = rule.getRawQuery() == null && openTail ? "*" : rule.getRawQuery();
            String fragmentPattern = rule.getRawFragment() == null && openTail ? "*" : rule.getRawFragment();
            return glob(target.getHost(), hostPattern, ".*")
                    && glob(Integer.toString(port), portPattern, "[0-9]*")
                    && glob(target.getRawPath(), path, ".*")
                    && optionalGlob(target.getRawQuery(), queryPattern)
                    && optionalGlob(target.getRawFragment(), fragmentPattern);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    /**
     * Lowercase and punycode each literal label; wildcard labels stay as written.
     * An IPv6 literal takes the same canonical form okhttp gives the target host,
     * so {@code [2001:0db8::1]} matches {@code [2001:db8::1]}.
     */
    private static String asciiHostPattern(String host) {
        if (host.startsWith("[")) return okhttp3.HttpUrl.get("http://" + host + "/").uri().getHost();
        String[] labels = host.split("\\.", -1);
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i];
            if (!label.contains("*") && !label.isEmpty()) {
                label = java.net.IDN.toASCII(label, java.net.IDN.ALLOW_UNASSIGNED);
            }
            labels[i] = label.toLowerCase(java.util.Locale.ROOT);
        }
        return String.join(".", labels);
    }

    /** A {@code *} query/fragment rule also accepts a URL that has none. */
    private static boolean optionalGlob(String value, String pattern) {
        if ("*".equals(pattern)) return true;
        return glob(value, pattern, ".*");
    }

    private static boolean glob(String value, String pattern, String wildcard) {
        if (value == null || pattern == null) return value == pattern;
        String regex = java.util.Arrays.stream(pattern.split("\\*", -1))
                .map(Pattern::quote).collect(java.util.stream.Collectors.joining(wildcard));
        return value.matches(regex);
    }
}
