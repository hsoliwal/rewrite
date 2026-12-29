// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.recall;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.StringJoiner;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Canonical OR1 transport. No activation, filesystem access or implicit class loading. */
public final class RecipePlan {
    private static final Pattern ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,127}");
    private static final Pattern NAME =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*(?:\\.[A-Za-z_][A-Za-z0-9_$]*)+");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public record Step(String id, String name, List<String> requires, Map<String, String> options) {
        public Step {
            requires = List.copyOf(requires);
            options = Map.copyOf(options);
        }

        @Override public String toString() {
            return id + " " + name;
        }
    }

    private final List<Step> steps;
    private final String before;
    private final String after;
    private final String context;
    private final String wire;

    private RecipePlan(String[] header, List<Step> steps, String wire) {
        this.steps = List.copyOf(steps);
        before = header[1];
        context = header[2];
        after = header[3];
        this.wire = wire;
    }

    public List<Step> steps() { return steps; }
    public String before() { return before; }
    public String after() { return after; }
    public String context() { return context; }
    public String id() { return sha256(wire); }
    public String wire() { return wire; }

    public static String sha256(String text) {
        try {
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
                throw new IllegalArgumentException("Invalid Unicode");
            }
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The caller supplies a digest pinned independently of the plan transport. */
    public static RecipePlan read(String wire, String pinnedId) {
        require(wire.length() <= 1_048_576 && wire.endsWith("\n") && sha256(wire).equals(pinnedId));
        String[] rows = wire.substring(0, wire.length() - 1).split("\n", 130);
        require(rows.length >= 2 && rows.length <= 129);
        String[] header = rows[0].split("\t", -1);
        require(header.length == 4 && "OR1".equals(header[0]));
        for (int i = 1; i < 4; i++) require(DIGEST.matcher(header[i]).matches());
        var declared = new ArrayList<Step>();
        for (int i = 1; i < rows.length; i++) {
            String[] fields = rows[i].split("\t", 5);
            require(fields.length == 4 && ID.matcher(fields[0]).matches());
            require(fields[1].length() <= 256 && NAME.matcher(fields[1]).matches());
            List<String> deps = fields[2].isEmpty() ? List.of() : Arrays.asList(fields[2].split(",", 129));
            Step step = new Step(fields[0], fields[1], deps, decode(fields[3]));
            declared.add(step);
        }
        RecipePlan rebuilt = capture(header[1], header[2], header[3], declared);
        require(wire.equals(rebuilt.wire()));
        return rebuilt;
    }

    /** Record typed configured occurrences in deterministic dependency order, without activation. */
    public static RecipePlan capture(String before, String context, String after, List<Step> declared) {
        require(!declared.isEmpty() && declared.size() <= 128);
        String[] header = {"OR1", before, context, after};
        for (int i = 1; i < 4; i++) require(DIGEST.matcher(header[i]).matches());
        var pending = new TreeMap<String, Step>();
        int edges = 0;
        for (Step step : declared) {
            require(ID.matcher(step.id()).matches() && step.name().length() <= 256);
            require(NAME.matcher(step.name()).matches() && step.options().size() <= 32);
            edges += step.requires().size();
            require(edges <= 1024 && new HashSet<>(step.requires()).size() == step.requires().size());
            require(pending.put(step.id(), new Step(step.id(), step.name(),
                    step.requires().stream().sorted().toList(), step.options())) == null);
        }
        var wire = new StringBuilder(String.join("\t", header)).append('\n');
        Set<String> done = new HashSet<>();
        var order = new ArrayList<Step>();
        while (!pending.isEmpty()) {
            Step step = pending.values().stream().filter(s -> done.containsAll(s.requires()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Unresolved dependencies"));
            var options = new StringJoiner(",");
            new TreeMap<>(step.options()).forEach((key, value) -> {
                require(ID.matcher(key).matches() && value.codePointCount(0, value.length()) <= 4096);
                require(StandardCharsets.UTF_8.newEncoder().canEncode(value));
                options.add(key + ":" + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(value.getBytes(StandardCharsets.UTF_8)));
            });
            wire.append(step.id()).append('\t').append(step.name()).append('\t')
                    .append(String.join(",", step.requires())).append('\t').append(options).append('\n');
            require(wire.length() <= 1_048_576);
            order.add(step);
            done.add(step.id());
            pending.remove(step.id());
        }
        return new RecipePlan(header, order, wire.toString());
    }

    private static Map<String, String> decode(String field) {
        if (field.isEmpty()) return Map.of();
        var result = new TreeMap<String, String>();
        String[] items = field.split(",", 33);
        require(items.length <= 32);
        for (String item : items) {
            int colon = item.indexOf(':');
            require(colon > 0);
            String key = item.substring(0, colon);
            require(ID.matcher(key).matches() && (result.isEmpty() || result.lastKey().compareTo(key) < 0));
            String encoded = item.substring(colon + 1);
            String value = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            require(value.codePointCount(0, value.length()) <= 4096);
            require(Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8))
                    .equals(encoded));
            result.put(key, value);
        }
        return result;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid or unpinned OR1 plan");
    }
}
