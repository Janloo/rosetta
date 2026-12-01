package dev.rosetta.compiler.check;

import dev.rosetta.compiler.ast.PatternAst;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Maranget pattern-matrix exhaustiveness and usefulness checker over closed Rosetta sum types
 * (port error unions, {@code opt[T]}, {@code enum[...]}, {@code union}, and {@code bool}).
 */
public final class MarangetExhaustivenessChecker {

    public record ExhaustivenessReport(
            boolean exhaustive,
            List<String> missingVariants,
            List<String> redundantArms,
            boolean forbiddenErrorWildcard
    ) {
    }

    private MarangetExhaustivenessChecker() {
    }

    public static ExhaustivenessReport checkPortErrorArms(
            List<String> requiredVariants,
            List<String> optionalVariants,
            List<PatternAst> patterns
    ) {
        Set<String> allowed = new LinkedHashSet<>(requiredVariants);
        allowed.addAll(optionalVariants);

        Set<String> covered = new LinkedHashSet<>();
        List<String> redundant = new ArrayList<>();
        boolean sawWildcard = false;

        for (PatternAst pat : patterns) {
            if (pat instanceof PatternAst.WildcardPat) {
                long remainingRequired = requiredVariants.stream().filter(v -> !covered.contains(v)).count();
                if (remainingRequired > 1) {
                    return new ExhaustivenessReport(false,
                            requiredVariants.stream().filter(v -> !covered.contains(v)).toList(),
                            redundant,
                            true);
                }
                if (sawWildcard || covered.containsAll(allowed)) {
                    redundant.add("_");
                }
                sawWildcard = true;
                covered.addAll(requiredVariants);
            } else if (pat instanceof PatternAst.VariantPat vp) {
                if (!allowed.contains(vp.name())) {
                    redundant.add(vp.name());
                } else if (!covered.add(vp.name())) {
                    redundant.add(vp.name());
                }
            }
        }

        List<String> missing = new ArrayList<>();
        for (String req : requiredVariants) {
            if (!covered.contains(req)) {
                missing.add(req);
            }
        }
        return new ExhaustivenessReport(missing.isEmpty(), missing, redundant, false);
    }

    public static ExhaustivenessReport checkClosedConstructors(
            List<String> constructors,
            List<PatternAst> patterns
    ) {
        // Matrix specialization over 1-column constructor universe C = constructors
        Set<String> universe = new LinkedHashSet<>(constructors);
        List<List<PatternAst>> matrix = new ArrayList<>();
        List<String> redundant = new ArrayList<>();

        for (PatternAst pat : patterns) {
            if (!isUseful(matrix, List.of(pat), universe)) {
                redundant.add(describePattern(pat));
            }
            matrix.add(List.of(pat));
        }

        List<String> missing = new ArrayList<>();
        for (String ctor : universe) {
            PatternAst probe = ("true".equals(ctor) || "false".equals(ctor))
                    ? new PatternAst.LiteralPat(new dev.rosetta.compiler.ast.LiteralAst.BoolLit(Boolean.parseBoolean(ctor)))
                    : new PatternAst.VariantPat(ctor, false, List.of());
            if (isUseful(matrix, List.of(probe), universe)) {
                missing.add(ctor);
            }
        }
        return new ExhaustivenessReport(missing.isEmpty(), missing, redundant, false);
    }

    private static boolean isUseful(
            List<List<PatternAst>> matrixP,
            List<PatternAst> vectorQ,
            Set<String> universe
    ) {
        if (matrixP.isEmpty()) {
            return true;
        }
        if (vectorQ.isEmpty()) {
            return false;
        }
        PatternAst q0 = vectorQ.get(0);
        String qCtor = extractCtorName(q0);
        if (qCtor != null) {
            List<List<PatternAst>> specP = specialize(matrixP, qCtor);
            return isUseful(specP, vectorQ.subList(1, vectorQ.size()), universe);
        }

        // Wildcard q0: check if constructor signature in column 0 is complete
        Set<String> appearing = new LinkedHashSet<>();
        for (List<PatternAst> row : matrixP) {
            String c = extractCtorName(row.get(0));
            if (c != null) {
                appearing.add(c);
            }
        }
        if (appearing.containsAll(universe) && !universe.isEmpty()) {
            for (String c : universe) {
                if (isUseful(specialize(matrixP, c), vectorQ.subList(1, vectorQ.size()), universe)) {
                    return true;
                }
            }
            return false;
        }
        List<List<PatternAst>> defP = defaultMatrix(matrixP);
        return isUseful(defP, vectorQ.subList(1, vectorQ.size()), universe);
    }

    private static List<List<PatternAst>> specialize(List<List<PatternAst>> matrix, String ctor) {
        List<List<PatternAst>> out = new ArrayList<>();
        for (List<PatternAst> row : matrix) {
            PatternAst p0 = row.get(0);
            if (p0 instanceof PatternAst.WildcardPat) {
                out.add(row.subList(1, row.size()));
            } else if (ctor.equals(extractCtorName(p0))) {
                out.add(row.subList(1, row.size()));
            }
        }
        return out;
    }

    private static List<List<PatternAst>> defaultMatrix(List<List<PatternAst>> matrix) {
        List<List<PatternAst>> out = new ArrayList<>();
        for (List<PatternAst> row : matrix) {
            if (row.get(0) instanceof PatternAst.WildcardPat) {
                out.add(row.subList(1, row.size()));
            }
        }
        return out;
    }

    private static String extractCtorName(PatternAst pat) {
        return switch (pat) {
            case PatternAst.WildcardPat ignored -> null;
            case PatternAst.VariantPat vp -> vp.name();
            case PatternAst.LiteralPat lp -> switch (lp.literal()) {
                case dev.rosetta.compiler.ast.LiteralAst.BoolLit b -> Boolean.toString(b.value());
                case dev.rosetta.compiler.ast.LiteralAst.IntLit i -> i.raw();
                case dev.rosetta.compiler.ast.LiteralAst.DecLit d -> d.raw();
                case dev.rosetta.compiler.ast.LiteralAst.StrLit s -> s.value();
            };
        };
    }

    private static String describePattern(PatternAst pat) {
        String c = extractCtorName(pat);
        return c == null ? "_" : c;
    }
}
