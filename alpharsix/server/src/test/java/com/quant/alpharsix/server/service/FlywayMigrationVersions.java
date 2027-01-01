package com.quant.alpharsix.server.service;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the highest {@code Vn__*.sql} version from {@code classpath:db/migration}. */
final class FlywayMigrationVersions {

    private static final Pattern VERSIONED_SQL = Pattern.compile("^V(\\d+)__.*\\.sql$");

    private FlywayMigrationVersions() {
    }

    static String latestVersion() {
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver()
                    .getResources("classpath*:db/migration/V*.sql");
            int max = 0;
            for (Resource resource : resources) {
                String filename = resource.getFilename();
                if (filename == null) {
                    continue;
                }
                Matcher matcher = VERSIONED_SQL.matcher(filename);
                if (matcher.matches()) {
                    max = Math.max(max, Integer.parseInt(matcher.group(1)));
                }
            }
            if (max == 0) {
                throw new IllegalStateException("No Flyway migrations found under classpath:db/migration");
            }
            return Integer.toString(max);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read Flyway migrations from classpath:db/migration", e);
        }
    }
}
