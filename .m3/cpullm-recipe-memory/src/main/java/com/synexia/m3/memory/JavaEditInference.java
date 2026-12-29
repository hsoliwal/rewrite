// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import com.synexia.m3.memory.EditCapture.Reason;
import com.synexia.m3.memory.RecipePlan.Operation;
import com.synexia.m3.memory.RecipePlan.Step;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Bounded proposal extraction. Traversal order suggests pairs and never authorizes a substitution. */
final class JavaEditInference {
    private static final int MAX_CHANGES = 32;

    private JavaEditInference() {}

    static final class Unresolved extends Exception {
        private static final long serialVersionUID = 1L;

        private final Reason reason;

        Unresolved(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        Reason reason() {
            return reason;
        }
    }

    static RecipePlan infer(RecipePlan.Metadata meta, String before, String after) throws Unresolved {
        if (before.equals(after)) {
            throw new Unresolved(Reason.NO_CHANGE);
        }
        var engine = new RewritePass();
        Facts original = inspect(engine, before);
        Facts expected = inspect(engine, after);
        var steps = new ArrayList<Step>();
        var types = changes(original.types, expected.types);
        append(steps, types, Operation.CHANGE_TYPE, Set.of());
        Set<String> required = new TreeSet<>();
        if (!steps.isEmpty()) {
            steps.forEach(step -> required.add(step.id()));
            String intermediate;
            try {
                intermediate = engine.apply(meta.bind(steps), before);
            } catch (IllegalArgumentException | IllegalStateException refused) {
                throw new Unresolved(Reason.UNSUPPORTED_EDIT);
            }
            original = inspect(engine, intermediate);
        }
        append(steps, methodChanges(original.calls, expected.calls), Operation.CHANGE_METHOD_NAME, required);
        if (steps.isEmpty()) {
            throw new Unresolved(Reason.UNSUPPORTED_EDIT);
        }
        return meta.bind(steps);
    }

    private static Facts inspect(RewritePass engine, String source) throws Unresolved {
        var facts = new Facts();
        try {
            new Collector().visit(engine.parse(source), facts);
        } catch (IllegalArgumentException | IllegalStateException malformed) {
            throw new Unresolved(Reason.INVALID_SOURCE);
        }
        return facts;
    }

    private static Map<String, String> changes(List<String> before, List<String> after) throws Unresolved {
        requireSameSize(before, after);
        Map<String, String> changes = new TreeMap<>();
        for (int i = 0; i < before.size(); i++) {
            if (!before.get(i).equals(after.get(i))) {
                add(changes, before.get(i), after.get(i));
            }
        }
        return changes;
    }

    private static Map<String, String> methodChanges(List<J.MethodInvocation> before,
                                                     List<J.MethodInvocation> after) throws Unresolved {
        requireSameSize(before, after);
        Map<String, String> changes = new TreeMap<>();
        for (int i = 0; i < before.size(); i++) {
            J.MethodInvocation from = before.get(i);
            J.MethodInvocation to = after.get(i);
            if (from.getSimpleName().equals(to.getSimpleName())) {
                continue;
            }
            var signature = attributed(from);
            attributed(to);
            add(changes, MethodMatcher.methodPattern(signature), to.getSimpleName());
        }
        return changes;
    }

    private static JavaType.Method attributed(J.MethodInvocation call) throws Unresolved {
        JavaType.Method type = call.getMethodType();
        if (type == null || type.getDeclaringType() instanceof JavaType.Unknown
                || !call.getSimpleName().equals(type.getName())
                || type.getParameterTypes().stream().anyMatch(JavaType.Unknown.class::isInstance)) {
            throw new Unresolved(Reason.MISSING_ATTRIBUTION);
        }
        return type;
    }

    private static void requireSameSize(List<?> before, List<?> after) throws Unresolved {
        if (before.size() != after.size()) {
            throw new Unresolved(Reason.UNSUPPORTED_EDIT);
        }
    }

    private static void add(Map<String, String> changes, String from, String to) throws Unresolved {
        String previous = changes.putIfAbsent(from, to);
        if (previous != null && !previous.equals(to)) {
            throw new Unresolved(Reason.CONFLICT);
        }
        if (changes.size() > MAX_CHANGES || from.length() > 2048 || to.length() > 2048) {
            throw new Unresolved(Reason.LIMIT);
        }
    }

    private static void append(List<Step> steps, Map<String, String> changes, Operation op,
                               Set<String> requires) throws Unresolved {
        if (steps.size() + changes.size() > MAX_CHANGES) {
            throw new Unresolved(Reason.LIMIT);
        }
        String prefix = op == Operation.CHANGE_TYPE ? "type" : "method";
        int ordinal = 0;
        for (var change : changes.entrySet()) {
            String id = changes.size() == 1 ? prefix : prefix + "-" + ++ordinal;
            steps.add(new Step(id, op, change.getKey(), change.getValue(), requires));
        }
    }

    private static final class Facts {
        private final List<String> types = new ArrayList<>();
        private final List<J.MethodInvocation> calls = new ArrayList<>();
    }

    /** Imports can reorder independently. Match explicit class references in the body instead. */
    private static final class Collector extends JavaIsoVisitor<Facts> {
        @Override
        public J.Import visitImport(J.Import statement, Facts facts) {
            return statement;
        }

        @Override
        public J.Identifier visitIdentifier(J.Identifier identifier, Facts facts) {
            if (identifier.getFieldType() == null
                    && identifier.getType() instanceof JavaType.FullyQualified type
                    && !(type instanceof JavaType.Unknown)
                    && identifier.getSimpleName().equals(type.getClassName())) {
                facts.types.add(type.getFullyQualifiedName());
            }
            return super.visitIdentifier(identifier, facts);
        }

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, Facts facts) {
            facts.calls.add(call);
            return super.visitMethodInvocation(call, facts);
        }
    }
}
