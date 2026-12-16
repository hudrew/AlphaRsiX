package com.quant.alpharsix.backtest.research;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;

/** Standalone custody-side CLI. Not a service endpoint; native input and intermediate labels stay private. */
public final class PrivateHoldoutMicroExporter {
    private static final String ENABLED = "ALPHARSIX_PRIVATE_HOLDOUT_EXPORT_ENABLED";
    private static final String ROOT = "ALPHARSIX_PRIVATE_HOLDOUT_ROOT";
    private static final String KEY = "ALPHARSIX_HOLDOUT_CUSTODIAN_PUBLIC_KEY";
    private static final String KEY_PIN = "ALPHARSIX_HOLDOUT_CUSTODIAN_KEY_SHA256";
    private static final String TRAIN_KEY_PIN = "ALPHARSIX_HOLDOUT_TRAIN_KEY_SHA256";
    private static final String STRATEGY_PIN = "ALPHARSIX_HOLDOUT_FROZEN_STRATEGY_SHA256";
    private static final Set<PosixFilePermission> PRIVATE = PosixFilePermissions.fromString("rwx------");

    private PrivateHoldoutMicroExporter() {}

    public static void main(String[] args) throws Exception {
        run(args, System.getenv(), false);
    }

    // Fixture-only entry is not reachable from main; fixture output can never say HOLDOUT.
    static void run(String[] args, Map<String, String> env, boolean fixture) throws Exception {
        if (!"true".equals(env.get(ENABLED))) throw new IllegalArgumentException("Private HOLDOUT export is disabled");
        if (args.length != 5 || !args[4].matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException(
                    "PrivateHoldoutMicroExporter CONFIG FROZEN_PLAN COST_JSON HOLDOUT_INPUT NEW_OUTPUT_BASENAME");
        }
        Path config = realDirectory(Path.of(args[0]));
        Path plan = Path.of(args[1]);
        Path costs = Path.of(args[2]);
        Path input = realDirectory(Path.of(args[3]));
        Path root = realDirectory(Path.of(required(env, ROOT)));
        requireIsolation(config, input, root, fixture);
        Path out = root.resolve(args[4]);
        if (Files.exists(out, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Private output already exists");
        String costPin = required(env, BrokerCostAdmission.PIN_SETTING);
        if (!costPin.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid independently configured cost pin");
        try (var admission = PrivateHoldoutTickAdmission.stage(input, root, Path.of(required(env, KEY)),
                required(env, KEY_PIN), required(env, TRAIN_KEY_PIN), required(env, STRATEGY_PIN), fixture)) {
            if (!costPin.equals(admission.costSha())) throw new IllegalArgumentException("Independent cost pin disagrees with custody");
            MicroTableExporter.exportPrivate(config, plan, costs, out, costPin, admission);
        }
    }

    static void createPrivateOutput(Path out) throws IOException {
        Files.createDirectory(out, PosixFilePermissions.asFileAttribute(PRIVATE));
    }

    private static Path realDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected a real custody directory");
        return path.toRealPath();
    }

    private static void requireIsolation(Path config, Path input, Path root, boolean fixture) throws IOException {
        if (!Files.getFileStore(root).supportsFileAttributeView("posix")
                || !Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS).equals(PRIVATE)) {
            throw new IllegalArgumentException("Use an owner-only POSIX custody root (0700)");
        }
        if (overlap(input, root) || overlap(config, root) || overlap(config, input)) {
            throw new IllegalArgumentException("Config, raw custody input and private output must be disjoint");
        }
        if (!fixture && !Files.getFileStore(input).isReadOnly()) {
            throw new IllegalArgumentException("Raw HOLDOUT requires a read-only custody mount");
        }
    }

    private static boolean overlap(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing private setting " + name);
        return value;
    }
}
