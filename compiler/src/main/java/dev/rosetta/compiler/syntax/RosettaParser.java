package dev.rosetta.compiler.syntax;

import dev.rosetta.compiler.ast.DeclAst.AnnotationAst;
import dev.rosetta.compiler.ast.DeclAst.ArtifactDeclAst;
import dev.rosetta.compiler.ast.DeclAst.ErrorArmAst;
import dev.rosetta.compiler.ast.DeclAst.FieldDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeDeclAst;
import dev.rosetta.compiler.ast.DeclAst.NodeRhsAst;
import dev.rosetta.compiler.ast.DeclAst.OracleAst;
import dev.rosetta.compiler.ast.DeclAst.ParamDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PolicyRefAst;
import dev.rosetta.compiler.ast.DeclAst.PortDeclAst;
import dev.rosetta.compiler.ast.DeclAst.PortOpAst;
import dev.rosetta.compiler.ast.DeclAst.SchemaDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyDeclAst;
import dev.rosetta.compiler.ast.DeclAst.TopologyStmtAst;
import dev.rosetta.compiler.ast.DeclAst.TriggerAst;
import dev.rosetta.compiler.ast.DeclAst.VariantDeclAst;
import dev.rosetta.compiler.ast.ExprAst;
import dev.rosetta.compiler.ast.LiteralAst;
import dev.rosetta.compiler.ast.ModuleAst;
import dev.rosetta.compiler.ast.PatternAst;
import dev.rosetta.compiler.ast.SourceSpan;
import dev.rosetta.compiler.ast.TypeSpecAst;
import dev.rosetta.compiler.ast.TypeSpecAst.ConstraintAst;
import dev.rosetta.compiler.diag.CompilerDiagnostics;
import dev.rosetta.compiler.diag.RosettaCompileException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Deterministic LL(1) recursive-descent parser for Rosetta v0.1 & v0.2 canonical modules and AST patch fragments.
 * Aligned with {@code rosetta-v0.1.gbnf} and {@code rosetta-v0.2.gbnf}.
 */
public final class RosettaParser {

    private static final Set<String> HTTP_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH");

    private static final Set<String> RESERVED_KEYWORDS = Set.of(
            "module", "schema", "port", "policy", "artifact", "topology",
            "enum", "union", "op", "from", "on", "req", "ens", "inv",
            "guard", "else", "emit", "bind", "target", "serve",
            "if", "then", "match", "fn", "true", "false"
    );

    private final String sourceName;
    private final List<Token> tokens;
    private int idx = 0;
    private String parsedModuleName;

    public RosettaParser(String sourceName, List<Token> tokens) {
        this.sourceName = sourceName == null ? "module" : sourceName;
        this.tokens = List.copyOf(tokens);
    }

    public static ModuleAst parse(String src) {
        return parse("module", src);
    }

    public static ModuleAst parse(String sourceName, String src) {
        List<Token> tokens = RosettaLexer.tokenize(sourceName, src);
        return new RosettaParser(sourceName, tokens).parseModule();
    }

    public static TypeSpecAst parseTypeSpecFragment(String src) {
        RosettaParser parser = new RosettaParser("fragment", RosettaLexer.tokenize("fragment", src));
        TypeSpecAst spec = parser.parseTypeSpec();
        parser.expect(TokenKind.EOF);
        return spec;
    }

    public static LiteralAst parseLiteralFragment(String src) {
        RosettaParser parser = new RosettaParser("fragment", RosettaLexer.tokenize("fragment", src));
        LiteralAst lit = parser.parseLiteral();
        parser.expect(TokenKind.EOF);
        return lit;
    }

    public static ExprAst parseExprFragment(String src) {
        RosettaParser parser = new RosettaParser("fragment", RosettaLexer.tokenize("fragment", src));
        ExprAst expr = parser.parseExpr();
        parser.expect(TokenKind.EOF);
        return expr;
    }

    public static PatternAst parsePatternFragment(String src) {
        RosettaParser parser = new RosettaParser("fragment", RosettaLexer.tokenize("fragment", src));
        PatternAst pat = parser.parsePattern();
        parser.expect(TokenKind.EOF);
        return pat;
    }

    public static PolicyRefAst parsePolicyRefFragment(String src) {
        String cleaned = src != null && src.trim().startsWith("@") ? src.trim().substring(1) : src;
        RosettaParser parser = new RosettaParser("fragment", RosettaLexer.tokenize("fragment", cleaned));
        PolicyRefAst ref = parser.parsePolicyRef();
        parser.expect(TokenKind.EOF);
        return ref;
    }

    public ModuleAst parseModule() {
        expectWord("module");
        String moduleName = expectIdent();
        this.parsedModuleName = moduleName;

        List<SchemaDeclAst> schemas = new ArrayList<>();
        List<PortDeclAst> ports = new ArrayList<>();
        List<PolicyDeclAst> policies = new ArrayList<>();
        List<ArtifactDeclAst> artifacts = new ArrayList<>();
        List<TopologyDeclAst> topologies = new ArrayList<>();

        int section = 0; // 0=schema, 1=port, 2=policy, 3=artifact, 4=topology
        while (peek().kind() != TokenKind.EOF) {
            List<AnnotationAst> anns = parseAnnotations();
            Token kw = peek();
            if (kw.isWord("schema")) {
                if (section > 0) {
                    throw error(kw, "port|policy|artifact|topology", "schema");
                }
                schemas.add(parseSchemaDecl(anns));
            } else if (kw.isWord("port")) {
                if (section > 1) {
                    throw error(kw, "policy|artifact|topology", "port");
                }
                section = 1;
                ports.add(parsePortDecl(anns));
            } else if (kw.isWord("policy")) {
                if (section > 2) {
                    throw error(kw, "artifact|topology", "policy");
                }
                section = 2;
                policies.add(parsePolicyDecl(anns));
            } else if (kw.isWord("artifact")) {
                if (section > 3) {
                    throw error(kw, "topology", "artifact");
                }
                section = 3;
                artifacts.add(parseArtifactDecl(anns));
            } else if (kw.isWord("topology")) {
                if (!anns.isEmpty()) {
                    throw error(kw, "schema|port|policy|artifact", "topology");
                }
                section = 4;
                topologies.add(parseTopologyDecl());
            } else {
                throw error(kw, "schema|port|policy|artifact|topology", kw.text());
            }
        }
        expect(TokenKind.EOF);
        return new ModuleAst(moduleName, schemas, ports, policies, artifacts, topologies);
    }

    private List<AnnotationAst> parseAnnotations() {
        List<AnnotationAst> list = new ArrayList<>();
        while (peek().kind() == TokenKind.AT) {
            Token at = advance();
            String name = expectAnyIdent();
            String arg = null;
            if (peek().kind() == TokenKind.LPAREN) {
                advance();
                arg = expect(TokenKind.STRING).text();
                expect(TokenKind.RPAREN);
            }
            list.add(new AnnotationAst(name, arg, at.span()));
        }
        return list;
    }

    private SchemaDeclAst parseSchemaDecl(List<AnnotationAst> annotations) {
        Token start = expectWord("schema");
        String name = expectIdent();
        if (peek().kind() == TokenKind.EQ) {
            advance();
            TypeSpecAst aliasType = parseTypeSpec();
            return new SchemaDeclAst(annotations, name, true, aliasType, List.of(), start.span());
        }
        expect(TokenKind.LBRACE);
        List<FieldDeclAst> fields = new ArrayList<>();
        if (peek().kind() != TokenKind.RBRACE) {
            fields.add(parseFieldDecl(true));
            while (peek().kind() == TokenKind.COMMA) {
                advance();
                fields.add(parseFieldDecl(true));
            }
        }
        expect(TokenKind.RBRACE);
        return new SchemaDeclAst(annotations, name, false, null, fields, start.span());
    }

    private FieldDeclAst parseFieldDecl(boolean allowAnnotations) {
        List<AnnotationAst> anns = allowAnnotations ? parseAnnotations() : List.of();
        Token nameTok = expectFieldOrParamIdent();
        expect(TokenKind.COLON);
        TypeSpecAst type = parseTypeSpec();
        LiteralAst defaultVal = null;
        if (peek().kind() == TokenKind.EQ) {
            advance();
            defaultVal = parseLiteral();
        }
        return new FieldDeclAst(anns, nameTok.text(), type, defaultVal, nameTok.span());
    }

    private List<FieldDeclAst> parseInlineFields() {
        List<FieldDeclAst> fields = new ArrayList<>();
        fields.add(parseFieldDecl(false));
        while (peek().kind() == TokenKind.COMMA) {
            advance();
            fields.add(parseFieldDecl(false));
        }
        return fields;
    }

    public TypeSpecAst parseTypeSpec() {
        Token t = peek();
        if (t.kind() == TokenKind.LBRACE) {
            advance();
            List<FieldDeclAst> fields = peek().kind() == TokenKind.RBRACE ? List.of() : parseInlineFields();
            expect(TokenKind.RBRACE);
            return new TypeSpecAst.InlineRecordType(fields);
        }
        if (t.kind() != TokenKind.IDENT) {
            throw error(t, "type_spec", t.text());
        }
        String word = advance().text();
        return switch (word) {
            case "str", "int", "dec" -> {
                List<ConstraintAst> constraints = peek().kind() == TokenKind.LPAREN
                        ? parseRefinementConstraints()
                        : List.of();
                yield new TypeSpecAst.PrimType(word, constraints);
            }
            case "bool", "uuid", "time", "date", "bytes", "unit" -> new TypeSpecAst.PrimType(word, List.of());
            case "list", "opt", "page" -> {
                expect(TokenKind.LBRACKET);
                TypeSpecAst elem = parseTypeSpec();
                expect(TokenKind.RBRACKET);
                yield new TypeSpecAst.ContainerType(word, List.of(elem));
            }
            case "map" -> {
                expect(TokenKind.LBRACKET);
                TypeSpecAst k = parseTypeSpec();
                expect(TokenKind.COMMA);
                TypeSpecAst v = parseTypeSpec();
                expect(TokenKind.RBRACKET);
                yield new TypeSpecAst.ContainerType("map", List.of(k, v));
            }
            case "pick", "omit" -> {
                expect(TokenKind.LBRACKET);
                String base = expectIdent();
                List<String> picked = new ArrayList<>();
                expect(TokenKind.COMMA);
                picked.add(expectFieldOrParamIdent().text());
                while (peek().kind() == TokenKind.COMMA) {
                    advance();
                    picked.add(expectFieldOrParamIdent().text());
                }
                expect(TokenKind.RBRACKET);
                yield "pick".equals(word)
                        ? new TypeSpecAst.PickType(base, picked)
                        : new TypeSpecAst.OmitType(base, picked);
            }
            case "extend" -> {
                expect(TokenKind.LBRACKET);
                TypeSpecAst base = parseTypeSpec();
                expect(TokenKind.COMMA);
                expect(TokenKind.LBRACE);
                List<FieldDeclAst> extra = parseInlineFields();
                expect(TokenKind.RBRACE);
                expect(TokenKind.RBRACKET);
                yield new TypeSpecAst.ExtendType(base, extra);
            }
            case "enum" -> {
                expect(TokenKind.LBRACKET);
                List<String> variants = new ArrayList<>();
                variants.add(expectIdent());
                while (peek().kind() == TokenKind.COMMA) {
                    advance();
                    variants.add(expectIdent());
                }
                expect(TokenKind.RBRACKET);
                yield new TypeSpecAst.EnumType(variants);
            }
            case "union" -> {
                expect(TokenKind.LBRACE);
                List<VariantDeclAst> variants = new ArrayList<>();
                variants.add(parseVariantDecl());
                while (peek().kind() == TokenKind.COMMA) {
                    advance();
                    variants.add(parseVariantDecl());
                }
                expect(TokenKind.RBRACE);
                yield new TypeSpecAst.UnionType(variants);
            }
            default -> {
                List<TypeSpecAst> typeArgs = new ArrayList<>();
                if (peek().kind() == TokenKind.LBRACKET) {
                    advance();
                    typeArgs.add(parseTypeSpec());
                    while (peek().kind() == TokenKind.COMMA) {
                        advance();
                        typeArgs.add(parseTypeSpec());
                    }
                    expect(TokenKind.RBRACKET);
                }
                yield new TypeSpecAst.RefType(word, typeArgs);
            }
        };
    }

    private List<ConstraintAst> parseRefinementConstraints() {
        expect(TokenKind.LPAREN);
        List<ConstraintAst> list = new ArrayList<>();
        list.add(parseConstraint());
        while (peek().kind() == TokenKind.COMMA) {
            advance();
            list.add(parseConstraint());
        }
        expect(TokenKind.RPAREN);
        return list;
    }

    private ConstraintAst parseConstraint() {
        Token t = peek();
        return switch (t.kind()) {
            case GT_EQ, GT, LT_EQ, LT -> {
                String op = advance().text();
                String num = readSignedNumberRaw();
                yield new ConstraintAst.CmpConstraint(op, num);
            }
            case TILDE -> {
                advance();
                String regex = expect(TokenKind.STRING).text();
                yield new ConstraintAst.RegexConstraint(regex);
            }
            default -> {
                String min = readSignedNumberRaw();
                expect(TokenKind.DOT_DOT);
                String max = readSignedNumberRaw();
                yield new ConstraintAst.RangeConstraint(min, max);
            }
        };
    }

    private String readSignedNumberRaw() {
        boolean neg = false;
        if (peek().kind() == TokenKind.MINUS) {
            advance();
            neg = true;
        }
        Token num = peek();
        if (num.kind() != TokenKind.INT && num.kind() != TokenKind.DEC) {
            throw error(num, "number", num.text());
        }
        advance();
        return neg ? "-" + num.text() : num.text();
    }

    private VariantDeclAst parseVariantDecl() {
        String name = expectIdent();
        List<FieldDeclAst> fields = List.of();
        if (peek().kind() == TokenKind.LPAREN) {
            advance();
            if (peek().kind() != TokenKind.RPAREN) {
                fields = parseInlineFields();
            }
            expect(TokenKind.RPAREN);
        }
        return new VariantDeclAst(name, fields);
    }

    private PortDeclAst parsePortDecl(List<AnnotationAst> annotations) {
        Token start = expectWord("port");
        String name = expectIdent();
        String fromCoord = null;
        if (peek().isWord("from")) {
            advance();
            fromCoord = expect(TokenKind.STRING).text();
        }
        expect(TokenKind.LBRACE);
        List<PortOpAst> ops = new ArrayList<>();
        if (peek().kind() == TokenKind.RBRACE) {
            throw error(peek(), "op", "}");
        }
        while (peek().kind() != TokenKind.RBRACE) {
            ops.add(parsePortOp());
        }
        expect(TokenKind.RBRACE);
        return new PortDeclAst(annotations, name, fromCoord, ops, start.span());
    }

    private PortOpAst parsePortOp() {
        Token start = expectWord("op");
        String name = expectFieldOrParamIdent().text();
        List<String> typeParams = new ArrayList<>();
        if (peek().kind() == TokenKind.LBRACKET) {
            advance();
            typeParams.add(expectIdent());
            while (peek().kind() == TokenKind.COMMA) {
                advance();
                typeParams.add(expectIdent());
            }
            expect(TokenKind.RBRACKET);
        }
        expect(TokenKind.LPAREN);
        List<ParamDeclAst> params = peek().kind() == TokenKind.RPAREN ? List.of() : parseParamList();
        expect(TokenKind.RPAREN);
        expect(TokenKind.ARROW);
        TypeSpecAst ret = parseTypeSpec();
        List<VariantDeclAst> errs = new ArrayList<>();
        if (peek().kind() == TokenKind.BANG) {
            advance();
            errs.add(parseVariantDecl());
            while (peek().kind() == TokenKind.PIPE) {
                advance();
                errs.add(parseVariantDecl());
            }
        }
        return new PortOpAst(name, typeParams, params, ret, errs, start.span());
    }

    private PolicyDeclAst parsePolicyDecl(List<AnnotationAst> annotations) {
        Token start = expectWord("policy");
        String name = expectIdent();
        List<ParamDeclAst> params = List.of();
        if (peek().kind() == TokenKind.LPAREN) {
            advance();
            if (peek().kind() != TokenKind.RPAREN) {
                params = parseParamList();
            }
            expect(TokenKind.RPAREN);
        }
        expect(TokenKind.LBRACE);
        if (peek().kind() != TokenKind.PIPE) {
            throw error(peek(), "|", peek().text());
        }
        List<ErrorArmAst> arms = new ArrayList<>();
        while (peek().kind() == TokenKind.PIPE) {
            Token pipeTok = advance();
            Token patStart = peek();
            PatternAst pat = parsePattern();
            if (!(pat instanceof PatternAst.VariantPat)) {
                throw error(patStart, "variant_pattern_no_wildcard", patStart.text());
            }
            expect(TokenKind.ARROW);
            ExprAst handler = parseExpr();
            arms.add(new ErrorArmAst(pat, handler, pipeTok.span()));
        }
        expect(TokenKind.RBRACE);
        return new PolicyDeclAst(annotations, name, params, arms, start.span());
    }

    public PolicyRefAst parsePolicyRef() {
        Token start = peek();
        String policyName = expectIdent();
        List<ExprAst> args = List.of();
        if (peek().kind() == TokenKind.LPAREN) {
            advance();
            if (peek().kind() != TokenKind.RPAREN) {
                args = parseArgList();
            }
            expect(TokenKind.RPAREN);
        }
        return new PolicyRefAst(policyName, args, start.span());
    }

    private List<ParamDeclAst> parseParamList() {
        List<ParamDeclAst> list = new ArrayList<>();
        list.add(parseParamDecl());
        while (peek().kind() == TokenKind.COMMA) {
            advance();
            list.add(parseParamDecl());
        }
        return list;
    }

    private ParamDeclAst parseParamDecl() {
        List<AnnotationAst> anns = parseAnnotations();
        String name = expectFieldOrParamIdent().text();
        expect(TokenKind.COLON);
        TypeSpecAst type = parseTypeSpec();
        return new ParamDeclAst(anns, name, type);
    }

    private ArtifactDeclAst parseArtifactDecl(List<AnnotationAst> annotations) {
        Token start = expectWord("artifact");
        String qname = parseQualifiedIdent();
        expect(TokenKind.LBRACKET);
        List<String> caps = new ArrayList<>();
        if (peek().kind() != TokenKind.RBRACKET) {
            caps.add(expectIdent());
            while (peek().kind() == TokenKind.COMMA) {
                advance();
                caps.add(expectIdent());
            }
        }
        expect(TokenKind.RBRACKET);
        expect(TokenKind.ARROW);
        TypeSpecAst returnType = parseTypeSpec();
        expect(TokenKind.LBRACE);

        TriggerAst trigger = null;
        if (peek().isWord("on")) {
            advance();
            if (peek().isWord("http")) {
                advance();
                if (peek().isWord("fallback")) {
                    advance();
                    trigger = new TriggerAst.HttpTrigger("*", "*");
                } else {
                    Token methodTok = peek();
                    if (methodTok.kind() != TokenKind.IDENT || !HTTP_METHODS.contains(methodTok.text())) {
                        throw error(methodTok, "GET|POST|PUT|DELETE|PATCH|fallback", methodTok.text());
                    }
                    advance();
                    String pathPattern = expect(TokenKind.STRING).text();
                    trigger = new TriggerAst.HttpTrigger(methodTok.text(), pathPattern);
                }
            } else if (peek().isWord("call")) {
                advance();
                expect(TokenKind.LPAREN);
                List<ParamDeclAst> params = peek().kind() == TokenKind.RPAREN ? List.of() : parseParamList();
                expect(TokenKind.RPAREN);
                trigger = new TriggerAst.CallTrigger(params);
            } else {
                throw error(peek(), "http|call", peek().text());
            }
        }

        List<PolicyRefAst> usedPolicies = new ArrayList<>();
        if (peek().isWord("use") && peek(1).isWord("policy")) {
            advance(); // use
            advance(); // policy
            usedPolicies.add(parsePolicyRef());
            while (peek().kind() == TokenKind.COMMA) {
                advance();
                usedPolicies.add(parsePolicyRef());
            }
        }

        List<OracleAst> oracles = new ArrayList<>();
        while (peek().isWord("req") || peek().isWord("ens") || peek().isWord("inv")) {
            Token okw = advance();
            ExprAst oexpr = parseExpr();
            oracles.add(new OracleAst(okw.text(), oexpr, okw.span()));
        }

        List<NodeDeclAst> nodes = new ArrayList<>();
        while (!peek().isWord("emit") && peek().kind() != TokenKind.RBRACE && peek().kind() != TokenKind.EOF) {
            nodes.add(parseNodeDecl());
        }

        expectWord("emit");
        ExprAst emitExpr = parseExpr();
        expect(TokenKind.RBRACE);

        return new ArtifactDeclAst(
                annotations,
                qname,
                caps,
                returnType,
                trigger,
                usedPolicies,
                oracles,
                nodes,
                emitExpr,
                start.span()
        );
    }

    private NodeDeclAst parseNodeDecl() {
        Token idTok = expectFieldOrParamIdent();
        if (RESERVED_KEYWORDS.contains(idTok.text())) {
            throw error(idTok, "node_id", idTok.text());
        }
        expect(TokenKind.EQ);
        NodeRhsAst rhs;
        if (peek().isWord("guard")) {
            advance();
            ExprAst cond = parseExpr();
            expectWord("else");
            String elseErr = expectIdent();
            rhs = new NodeRhsAst.GuardRhs(cond, elseErr);
        } else {
            rhs = new NodeRhsAst.ExprRhs(parseExpr());
        }

        List<ErrorArmAst> errorArms = new ArrayList<>();
        List<PolicyRefAst> policyRefs = new ArrayList<>();
        while (peek().kind() == TokenKind.PIPE) {
            Token pipeTok = advance();
            if (peek().kind() == TokenKind.AT) {
                advance(); // @
                policyRefs.add(parsePolicyRef());
            } else {
                if (!policyRefs.isEmpty()) {
                    throw error(peek(), "@policy_ref", peek().text());
                }
                PatternAst pat = parsePattern();
                expect(TokenKind.ARROW);
                ExprAst handler = parseExpr();
                errorArms.add(new ErrorArmAst(pat, handler, pipeTok.span()));
            }
        }
        return new NodeDeclAst(idTok.text(), rhs, errorArms, policyRefs, idTok.span());
    }

    private TopologyDeclAst parseTopologyDecl() {
        Token start = expectWord("topology");
        String name = expectIdent();
        expect(TokenKind.LBRACE);
        List<TopologyStmtAst> stmts = new ArrayList<>();
        if (peek().kind() == TokenKind.RBRACE) {
            throw error(peek(), "target|serve|bind", "}");
        }
        while (peek().kind() != TokenKind.RBRACE) {
            Token kw = peek();
            if (kw.isWord("target")) {
                advance();
                stmts.add(new TopologyStmtAst.TargetStmt(expect(TokenKind.STRING).text()));
            } else if (kw.isWord("serve")) {
                advance();
                if (peek().kind() == TokenKind.STAR) {
                    advance();
                    stmts.add(TopologyStmtAst.ServeStmt.wildcardAll());
                } else {
                    expect(TokenKind.LBRACKET);
                    List<String> arts = new ArrayList<>();
                    arts.add(parseQualifiedIdent());
                    while (peek().kind() == TokenKind.COMMA) {
                        advance();
                        arts.add(parseQualifiedIdent());
                    }
                    expect(TokenKind.RBRACKET);
                    stmts.add(new TopologyStmtAst.ServeStmt(arts));
                }
            } else if (kw.isWord("bind")) {
                advance();
                String portName = expectIdent();
                expect(TokenKind.EQ);
                ExprAst provider = parseExpr();
                stmts.add(new TopologyStmtAst.BindStmt(portName, provider));
            } else {
                throw error(kw, "target|serve|bind", kw.text());
            }
        }
        expect(TokenKind.RBRACE);
        return new TopologyDeclAst(name, stmts, start.span());
    }

    private String parseQualifiedIdent() {
        StringBuilder sb = new StringBuilder(expectAnyIdent());
        while (peek().kind() == TokenKind.DOT) {
            advance();
            sb.append('.').append(expectAnyIdent());
        }
        return sb.toString();
    }

    public ExprAst parseExpr() {
        return parseOrExpr();
    }

    private ExprAst parseOrExpr() {
        ExprAst left = parseAndExpr();
        while (peek().kind() == TokenKind.OR_OR) {
            advance();
            left = new ExprAst.BinaryExpr("||", left, parseAndExpr());
        }
        return left;
    }

    private ExprAst parseAndExpr() {
        ExprAst left = parseCmpExpr();
        while (peek().kind() == TokenKind.AND_AND) {
            advance();
            left = new ExprAst.BinaryExpr("&&", left, parseCmpExpr());
        }
        return left;
    }

    private ExprAst parseCmpExpr() {
        ExprAst left = parseAddExpr();
        TokenKind k = peek().kind();
        if (k == TokenKind.EQ_EQ || k == TokenKind.BANG_EQ
                || k == TokenKind.LT_EQ || k == TokenKind.LT
                || k == TokenKind.GT_EQ || k == TokenKind.GT) {
            String op = advance().text();
            ExprAst right = parseAddExpr();
            return new ExprAst.BinaryExpr(op, left, right);
        }
        return left;
    }

    private ExprAst parseAddExpr() {
        ExprAst left = parseMulExpr();
        while (peek().kind() == TokenKind.PLUS || peek().kind() == TokenKind.MINUS) {
            String op = advance().text();
            left = new ExprAst.BinaryExpr(op, left, parseMulExpr());
        }
        return left;
    }

    private ExprAst parseMulExpr() {
        ExprAst left = parseUnaryExpr();
        while (peek().kind() == TokenKind.STAR
                || peek().kind() == TokenKind.SLASH
                || peek().kind() == TokenKind.PERCENT) {
            String op = advance().text();
            left = new ExprAst.BinaryExpr(op, left, parseUnaryExpr());
        }
        return left;
    }

    private ExprAst parseUnaryExpr() {
        Token t = peek();
        if (t.kind() == TokenKind.BANG) {
            advance();
            return new ExprAst.UnaryExpr("!", parseUnaryExpr());
        }
        if (t.kind() == TokenKind.MINUS) {
            Token next = peek(1);
            if (t.line() == next.line() && t.col() + 1 == next.col()
                    && (next.kind() == TokenKind.INT || next.kind() == TokenKind.DEC)) {
                return new ExprAst.LiteralExpr(parseLiteral());
            }
            advance();
            return new ExprAst.UnaryExpr("-", parseUnaryExpr());
        }
        return parsePostfixExpr();
    }

    private ExprAst parsePostfixExpr() {
        ExprAst expr = parsePrimaryExpr();
        while (true) {
            Token next = peek();
            if (next.kind() == TokenKind.DOT) {
                advance();
                String field = expectFieldOrParamIdent().text();
                expr = new ExprAst.FieldAccessExpr(expr, field);
            } else if (next.kind() == TokenKind.LBRACKET) {
                advance();
                List<TypeSpecAst> typeArgs = new ArrayList<>();
                typeArgs.add(parseTypeSpec());
                while (peek().kind() == TokenKind.COMMA) {
                    advance();
                    typeArgs.add(parseTypeSpec());
                }
                expect(TokenKind.RBRACKET);
                expect(TokenKind.LPAREN);
                List<ExprAst> args = peek().kind() == TokenKind.RPAREN ? List.of() : parseArgList();
                expect(TokenKind.RPAREN);
                expr = new ExprAst.CallExpr(expr, typeArgs, args);
            } else if (next.kind() == TokenKind.LPAREN) {
                advance();
                List<ExprAst> args = peek().kind() == TokenKind.RPAREN ? List.of() : parseArgList();
                expect(TokenKind.RPAREN);
                expr = new ExprAst.CallExpr(expr, List.of(), args);
            } else {
                break;
            }
        }
        return expr;
    }

    private ExprAst parsePrimaryExpr() {
        Token t = peek();
        if (t.isWord("true") || t.isWord("false")
                || t.kind() == TokenKind.INT
                || t.kind() == TokenKind.DEC
                || t.kind() == TokenKind.STRING) {
            return new ExprAst.LiteralExpr(parseLiteral());
        }
        if (t.isWord("if")) {
            advance();
            ExprAst cond = parseExpr();
            expectWord("then");
            ExprAst thenExpr = parseExpr();
            expectWord("else");
            ExprAst elseExpr = parseExpr();
            return new ExprAst.IfExpr(cond, thenExpr, elseExpr);
        }
        if (t.isWord("match")) {
            advance();
            ExprAst scrutinee = parseExpr();
            expect(TokenKind.LBRACE);
            List<ExprAst.MatchArmAst> arms = new ArrayList<>();
            if (peek().kind() != TokenKind.PIPE) {
                throw error(peek(), "|", peek().text());
            }
            while (peek().kind() == TokenKind.PIPE) {
                advance();
                PatternAst pat = parsePattern();
                expect(TokenKind.ARROW);
                ExprAst body = parseExpr();
                arms.add(new ExprAst.MatchArmAst(pat, body));
            }
            expect(TokenKind.RBRACE);
            return new ExprAst.MatchExpr(scrutinee, arms);
        }
        if (t.isWord("fn")) {
            advance();
            expect(TokenKind.LPAREN);
            List<ParamDeclAst> params = peek().kind() == TokenKind.RPAREN ? List.of() : parseParamList();
            expect(TokenKind.RPAREN);
            expect(TokenKind.ARROW);
            ExprAst body = parseExpr();
            return new ExprAst.LambdaExpr(params, body);
        }
        if (t.kind() == TokenKind.LPAREN) {
            advance();
            ExprAst inner = parseExpr();
            expect(TokenKind.RPAREN);
            return new ExprAst.ParenExpr(inner);
        }
        if (t.kind() == TokenKind.LBRACE) {
            advance();
            if (peek().kind() == TokenKind.RBRACE) {
                advance();
                return new ExprAst.RecordExpr(null, List.of());
            }
            ExprAst spread = null;
            List<ExprAst.FieldAssignAst> fields = new ArrayList<>();
            if (peek().kind() == TokenKind.ELLIPSIS) {
                advance();
                spread = parseExpr();
                while (peek().kind() == TokenKind.COMMA) {
                    advance();
                    fields.add(parseFieldAssign());
                }
            } else {
                fields.add(parseFieldAssign());
                while (peek().kind() == TokenKind.COMMA) {
                    advance();
                    fields.add(parseFieldAssign());
                }
            }
            expect(TokenKind.RBRACE);
            return new ExprAst.RecordExpr(spread, fields);
        }
        if (t.kind() == TokenKind.LBRACKET) {
            advance();
            List<ExprAst> elems = peek().kind() == TokenKind.RBRACKET ? List.of() : parseArgList();
            expect(TokenKind.RBRACKET);
            return new ExprAst.ListExpr(elems);
        }
        if (t.kind() == TokenKind.IDENT) {
            if (RESERVED_KEYWORDS.contains(t.text())) {
                throw error(t, "expr", t.text());
            }
            advance();
            return new ExprAst.IdentExpr(t.text());
        }
        throw error(t, "expr", t.text());
    }

    private ExprAst.FieldAssignAst parseFieldAssign() {
        String name = expectFieldOrParamIdent().text();
        expect(TokenKind.COLON);
        ExprAst val = parseExpr();
        return new ExprAst.FieldAssignAst(name, val);
    }

    private List<ExprAst> parseArgList() {
        List<ExprAst> args = new ArrayList<>();
        args.add(parseExpr());
        while (peek().kind() == TokenKind.COMMA) {
            advance();
            args.add(parseExpr());
        }
        return args;
    }

    public PatternAst parsePattern() {
        Token t = peek();
        if (t.kind() == TokenKind.UNDERSCORE) {
            advance();
            return new PatternAst.WildcardPat();
        }
        if (t.isWord("true") || t.isWord("false")
                || t.kind() == TokenKind.INT
                || t.kind() == TokenKind.DEC
                || t.kind() == TokenKind.STRING
                || t.kind() == TokenKind.MINUS) {
            return new PatternAst.LiteralPat(parseLiteral());
        }
        if (t.kind() == TokenKind.IDENT) {
            String name = advance().text();
            boolean hasParens = false;
            List<String> bindings = new ArrayList<>();
            if (peek().kind() == TokenKind.LPAREN) {
                hasParens = true;
                advance();
                if (peek().kind() != TokenKind.RPAREN) {
                    bindings.add(parsePatItem());
                    while (peek().kind() == TokenKind.COMMA) {
                        advance();
                        bindings.add(parsePatItem());
                    }
                }
                expect(TokenKind.RPAREN);
            }
            return new PatternAst.VariantPat(name, hasParens, bindings);
        }
        throw error(t, "pattern", t.text());
    }

    private String parsePatItem() {
        Token t = peek();
        if (t.kind() == TokenKind.UNDERSCORE) {
            advance();
            return "_";
        }
        return expectFieldOrParamIdent().text();
    }

    public LiteralAst parseLiteral() {
        Token t = peek();
        if (t.isWord("true")) {
            advance();
            return new LiteralAst.BoolLit(true);
        }
        if (t.isWord("false")) {
            advance();
            return new LiteralAst.BoolLit(false);
        }
        if (t.kind() == TokenKind.STRING) {
            return new LiteralAst.StrLit(advance().text());
        }
        boolean neg = false;
        if (t.kind() == TokenKind.MINUS) {
            advance();
            neg = true;
        }
        Token num = peek();
        if (num.kind() == TokenKind.INT) {
            advance();
            String raw = neg ? "-" + num.text() : num.text();
            return new LiteralAst.IntLit(Long.parseLong(raw), raw);
        }
        if (num.kind() == TokenKind.DEC) {
            advance();
            String raw = neg ? "-" + num.text() : num.text();
            return new LiteralAst.DecLit(new BigDecimal(raw), raw);
        }
        throw error(num, "literal", num.text());
    }

    private Token peek() {
        return tokens.get(idx);
    }

    private Token peek(int offset) {
        int target = idx + offset;
        return target < tokens.size() ? tokens.get(target) : tokens.get(tokens.size() - 1);
    }

    private Token advance() {
        Token cur = tokens.get(idx);
        if (idx + 1 < tokens.size()) {
            idx++;
        }
        return cur;
    }

    private Token expect(TokenKind kind) {
        Token cur = peek();
        if (cur.kind() != kind) {
            throw error(cur, kind.name(), cur.text());
        }
        return advance();
    }

    private Token expectWord(String word) {
        Token cur = peek();
        if (!cur.isWord(word)) {
            throw error(cur, word, cur.text());
        }
        return advance();
    }

    private String expectIdent() {
        Token cur = peek();
        if (cur.kind() != TokenKind.IDENT || RESERVED_KEYWORDS.contains(cur.text())) {
            throw error(cur, "ident", cur.text());
        }
        return advance().text();
    }

    private String expectAnyIdent() {
        Token cur = peek();
        if (cur.kind() != TokenKind.IDENT) {
            throw error(cur, "ident", cur.text());
        }
        return advance().text();
    }

    private Token expectFieldOrParamIdent() {
        Token cur = peek();
        if (cur.kind() != TokenKind.IDENT) {
            throw error(cur, "ident", cur.text());
        }
        return advance();
    }

    private RosettaCompileException error(Token tok, String expected, String actual) {
        String originName = parsedModuleName != null ? parsedModuleName : sourceName;
        SourceSpan span = tok.span();
        return new RosettaCompileException(
                CompilerDiagnostics.parseError(originName, span.line(), span.col(), expected, actual)
        );
    }
}
