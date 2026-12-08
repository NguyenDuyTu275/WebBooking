package com.Nhom2.booking.config;

import java.util.ArrayList;
import java.util.List;

/** Front-end origins allowed to call the API and open the chat WebSocket; shared by CORS and WebSocket config. */
public final class AllowedOrigins {

    /** Local development, Vercel (production and preview deployments) and Railway. */
    public static final List<String> DEFAULT_PATTERNS = List.of(
            "http://localhost:*",
            "https://*.vercel.app",
            "https://*.railway.app"
    );

    private AllowedOrigins() {
    }

    /**
     * The defaults plus {@code cors.extra-origins} (env CORS_EXTRA_ORIGINS): a comma-separated list such as
     * {@code https://booking.example.com} for a custom domain. A bare "*" is refused because it would let every
     * website call the API from its visitors' browsers.
     */
    public static List<String> patterns(String extraOrigins) {
        List<String> patterns = new ArrayList<>(DEFAULT_PATTERNS);
        for (String origin : extraOrigins == null ? new String[0] : extraOrigins.split(",")) {
            // Browsers send the origin without a path, so a trailing slash would never match
            String pattern = origin.trim().replaceAll("/+$", "");
            if (pattern.equals("*")) {
                throw new IllegalArgumentException(
                        "cors.extra-origins must list front-end origins such as https://booking.example.com, not \"*\"");
            }
            if (!pattern.isEmpty()) {
                patterns.add(pattern);
            }
        }
        return List.copyOf(patterns);
    }
}
