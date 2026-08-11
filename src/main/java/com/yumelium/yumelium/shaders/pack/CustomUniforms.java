package com.yumelium.yumelium.shaders.pack;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The OptiFine/Iris CUSTOM UNIFORM engine: parses {@code uniform.float.<name>} / {@code variable.float.<name>}
 * expressions out of the (preprocessed) shaders.properties and evaluates them once per frame on the CPU.
 *
 * <p>BSL v10's lighting is dead without this (2026-08-11 gap analysis, M1): its {@code timeAngle} /
 * {@code timeBrightness} / {@code shadowFade} are custom uniforms — unset they read 0, which pins the sun at the
 * horizon and zeroes every direct-light term ({@code shadowMult *= shadowFade}). The expression subset implemented
 * here is what BSL v10.1.3 actually uses, plus the obvious neighbours: arithmetic {@code + - * / %}, comparisons,
 * {@code if(c,a,b)}, {@code in(x, v...)}, {@code smooth(id, val, upSeconds, downSeconds)} with per-id temporal
 * state, {@code clamp/min/max/abs/floor/frac/sin/cos/sqrt/pow/exp/log}, dotted inputs ({@code cameraPosition.y}),
 * and references to other variables/uniforms (lazy, memoized per frame, cycle-guarded — file order is irrelevant).</p>
 *
 * <p>Non-float declarations and unparseable expressions are skipped with ONE loud log each — the uniform then keeps
 * reading 0 in GLSL, exactly the pre-engine behaviour, instead of poisoning the rest of the set. Unknown input
 * identifiers evaluate to 0 with a one-shot log naming them (the vocabulary to extend next).</p>
 *
 * <p>Complementary note: its smoothed customs (rainFactor/thunderFactor/inRainy/inDry/inSnowy/eyeBrightnessM/…)
 * are ALSO parseable by this engine, but their upload stays with the verified hand-tuned machinery in
 * setSceneUniforms — IrisPipeline passes those names as {@code excludeFromUpload} so two smoothing implementations
 * never fight over one uniform.</p>
 */
public final class CustomUniforms {

    /** A parsed expression node. */
    private interface Node {
        float eval(Ctx c);
    }

    private static final class Def {
        final String name;
        final Node expr;
        final boolean uploaded; // uniform.* = uploaded to programs; variable.* = private intermediate

        Def(String name, Node expr, boolean uploaded) {
            this.name = name;
            this.expr = expr;
            this.uploaded = uploaded;
        }
    }

    /** Per-frame evaluation context. */
    private final class Ctx {
        final Map<String, Float> inputs;
        final Map<String, Float> memo = new java.util.HashMap<>();
        final Set<String> inFlight = new java.util.HashSet<>(); // cycle guard
        final float dt;

        Ctx(Map<String, Float> inputs, float dt) {
            this.inputs = inputs;
            this.dt = dt;
        }

        float resolve(String name) {
            Float memoed = this.memo.get(name);
            if (memoed != null) {
                return memoed;
            }
            Def def = defs.get(name);
            if (def != null) {
                if (!this.inFlight.add(name)) {
                    warnOnce("cycle through '" + name + "'");
                    return 0.0F;
                }
                float v = def.expr.eval(this);
                this.inFlight.remove(name);
                this.memo.put(name, v);
                return v;
            }
            Float input = this.inputs.get(name);
            if (input != null) {
                return input;
            }
            warnOnce("unknown identifier '" + name + "' (reads 0)");
            return 0.0F;
        }
    }

    private final Map<String, Def> defs;
    /** smooth(id, ...) temporal state, keyed by the pack's own integer id (OptiFine semantics: shared per id). */
    private final Map<Integer, float[]> smoothState = new java.util.HashMap<>(); // [value, initialized(0/1)]
    private final Map<String, Float> uniformValues = new LinkedHashMap<>();
    private final Set<String> warned = new java.util.HashSet<>();

    private CustomUniforms(Map<String, Def> defs) {
        this.defs = defs;
    }

    public static CustomUniforms empty() {
        return new CustomUniforms(java.util.Collections.emptyMap());
    }

    /** Parses every {@code uniform.<type>.<name>} / {@code variable.<type>.<name>} entry of the (already
     * preprocessed + option-macro-substituted) shaders.properties map. */
    public static CustomUniforms parse(Map<String, String> props) {
        Map<String, Def> defs = new LinkedHashMap<>();
        CustomUniforms engine = new CustomUniforms(defs);
        int uploaded = 0;
        for (Map.Entry<String, String> e : props.entrySet()) {
            String key = e.getKey();
            boolean isUniform = key.startsWith("uniform.");
            boolean isVariable = key.startsWith("variable.");
            if (!isUniform && !isVariable) {
                continue;
            }
            String rest = key.substring(isUniform ? 8 : 9);
            int dot = rest.indexOf('.');
            if (dot < 0) {
                continue;
            }
            String type = rest.substring(0, dot);
            String name = rest.substring(dot + 1);
            if (!"float".equals(type) && !"int".equals(type) && !"bool".equals(type)) {
                engine.warnOnce("type '" + type + "' unsupported (" + key + ") — M3 territory, uniform reads 0");
                continue;
            }
            try {
                Node node = new Parser(engine, e.getValue()).parseFully();
                defs.put(name, new Def(name, node, isUniform));
                if (isUniform) {
                    uploaded++;
                }
            } catch (RuntimeException ex) {
                engine.warnOnce("cannot parse '" + key + "' = " + e.getValue() + " (" + ex.getMessage() + ")");
            }
        }
        if (uploaded > 0) {
            me.jellysquid.mods.sodium.client.SodiumClientMod.logger().info(
                    "[Iris] custom uniform engine: " + uploaded + " uniforms + "
                            + (defs.size() - uploaded) + " variables parsed");
        }
        return engine;
    }

    public boolean isEmpty() {
        return this.defs.isEmpty();
    }

    /** Evaluates every {@code uniform.*} once for this frame. {@code dt} = seconds since the previous call
     * (clamped by the caller), driving {@code smooth()}. */
    public void evaluateFrame(Map<String, Float> inputs, float dt) {
        if (this.defs.isEmpty()) {
            return;
        }
        Ctx c = new Ctx(inputs, dt);
        for (Def def : this.defs.values()) {
            if (def.uploaded) {
                this.uniformValues.put(def.name, c.resolve(def.name));
            }
        }
    }

    /** The evaluated {@code uniform.*} values of the current frame (evaluation order preserved). */
    public Map<String, Float> uniformValues() {
        return this.uniformValues;
    }

    private void warnOnce(String msg) {
        if (this.warned.add(msg)) {
            me.jellysquid.mods.sodium.client.SodiumClientMod.logger().warn("[Iris] custom uniforms: " + msg);
        }
    }

    // --- smooth() ---------------------------------------------------------------------------------------------------

    /** OptiFine {@code smooth(id, target, upSeconds, downSeconds)}: exponential-style chase with the time constant
     * picked by direction. First evaluation SNAPS to the target — a world entering at full daylight must not fade its
     * biome/shadow flags in from 0 over the fade time. */
    private float smoothStep(int id, float target, float upSeconds, float downSeconds, float dt) {
        float[] state = this.smoothState.computeIfAbsent(id, k -> new float[]{0.0F, 0.0F});
        if (state[1] < 0.5F) {
            state[0] = target;
            state[1] = 1.0F;
            return target;
        }
        float tau = Math.max(target > state[0] ? upSeconds : downSeconds, 1.0e-3F);
        state[0] += (target - state[0]) * Math.min(1.0F, dt / tau);
        return state[0];
    }

    // --- parser -----------------------------------------------------------------------------------------------------

    /** Recursive descent over: comparison → additive → multiplicative → unary → primary. Single-level comparison
     * (no chained a&lt;b&lt;c — not a thing in these expressions). */
    private static final class Parser {
        private final CustomUniforms owner;
        private final String src;
        private int pos;

        Parser(CustomUniforms owner, String src) {
            this.owner = owner;
            this.src = src;
        }

        Node parseFully() {
            Node n = parseCompare();
            skipWs();
            if (this.pos < this.src.length()) {
                throw new RuntimeException("trailing input at " + this.pos);
            }
            return n;
        }

        private Node parseCompare() {
            Node left = parseAdditive();
            skipWs();
            String op = peekOp();
            if (op == null) {
                return left;
            }
            this.pos += op.length();
            Node right = parseAdditive();
            final Node l = left, r = right;
            switch (op) {
                case ">=": return c -> l.eval(c) >= r.eval(c) ? 1.0F : 0.0F;
                case "<=": return c -> l.eval(c) <= r.eval(c) ? 1.0F : 0.0F;
                case ">":  return c -> l.eval(c) > r.eval(c) ? 1.0F : 0.0F;
                case "<":  return c -> l.eval(c) < r.eval(c) ? 1.0F : 0.0F;
                case "==": return c -> l.eval(c) == r.eval(c) ? 1.0F : 0.0F;
                default:   return c -> l.eval(c) != r.eval(c) ? 1.0F : 0.0F; // "!="
            }
        }

        private String peekOp() {
            if (this.pos + 1 < this.src.length()) {
                String two = this.src.substring(this.pos, this.pos + 2);
                if (two.equals(">=") || two.equals("<=") || two.equals("==") || two.equals("!=")) {
                    return two;
                }
            }
            if (this.pos < this.src.length()) {
                char ch = this.src.charAt(this.pos);
                if (ch == '>' || ch == '<') {
                    return String.valueOf(ch);
                }
            }
            return null;
        }

        private Node parseAdditive() {
            Node n = parseMultiplicative();
            while (true) {
                skipWs();
                if (this.pos >= this.src.length()) {
                    return n;
                }
                char ch = this.src.charAt(this.pos);
                if (ch == '+') {
                    this.pos++;
                    final Node l = n, r = parseMultiplicative();
                    n = c -> l.eval(c) + r.eval(c);
                } else if (ch == '-') {
                    this.pos++;
                    final Node l = n, r = parseMultiplicative();
                    n = c -> l.eval(c) - r.eval(c);
                } else {
                    return n;
                }
            }
        }

        private Node parseMultiplicative() {
            Node n = parseUnary();
            while (true) {
                skipWs();
                if (this.pos >= this.src.length()) {
                    return n;
                }
                char ch = this.src.charAt(this.pos);
                if (ch == '*') {
                    this.pos++;
                    final Node l = n, r = parseUnary();
                    n = c -> l.eval(c) * r.eval(c);
                } else if (ch == '/') {
                    this.pos++;
                    final Node l = n, r = parseUnary();
                    n = c -> {
                        float d = r.eval(c);
                        return d == 0.0F ? 0.0F : l.eval(c) / d;
                    };
                } else if (ch == '%') {
                    this.pos++;
                    final Node l = n, r = parseUnary();
                    n = c -> {
                        float d = r.eval(c);
                        return d == 0.0F ? 0.0F : l.eval(c) % d;
                    };
                } else {
                    return n;
                }
            }
        }

        private Node parseUnary() {
            skipWs();
            if (this.pos < this.src.length() && this.src.charAt(this.pos) == '-') {
                this.pos++;
                final Node n = parseUnary();
                return c -> -n.eval(c);
            }
            if (this.pos < this.src.length() && this.src.charAt(this.pos) == '!') {
                this.pos++;
                final Node n = parseUnary();
                return c -> n.eval(c) != 0.0F ? 0.0F : 1.0F;
            }
            return parsePrimary();
        }

        private Node parsePrimary() {
            skipWs();
            if (this.pos >= this.src.length()) {
                throw new RuntimeException("unexpected end");
            }
            char ch = this.src.charAt(this.pos);
            if (ch == '(') {
                this.pos++;
                Node n = parseCompare();
                expect(')');
                return n;
            }
            if (Character.isDigit(ch) || ch == '.') {
                int start = this.pos;
                while (this.pos < this.src.length()
                        && (Character.isDigit(this.src.charAt(this.pos)) || this.src.charAt(this.pos) == '.')) {
                    this.pos++;
                }
                // OptiFine floats may carry a trailing f/F.
                if (this.pos < this.src.length()
                        && (this.src.charAt(this.pos) == 'f' || this.src.charAt(this.pos) == 'F')) {
                    this.pos++;
                    final float v = Float.parseFloat(this.src.substring(start, this.pos - 1));
                    return c -> v;
                }
                final float v = Float.parseFloat(this.src.substring(start, this.pos));
                return c -> v;
            }
            if (Character.isLetter(ch) || ch == '_') {
                int start = this.pos;
                while (this.pos < this.src.length() && isIdentChar(this.src.charAt(this.pos))) {
                    this.pos++;
                }
                String ident = this.src.substring(start, this.pos);
                skipWs();
                if (this.pos < this.src.length() && this.src.charAt(this.pos) == '(') {
                    this.pos++;
                    return parseCall(ident);
                }
                // Dotted member access (cameraPosition.y) resolves as the input key "cameraPosition.y".
                final String name = ident;
                return c -> c.resolve(name);
            }
            throw new RuntimeException("unexpected '" + ch + "' at " + this.pos);
        }

        private static boolean isIdentChar(char ch) {
            return Character.isLetterOrDigit(ch) || ch == '_' || ch == '.';
        }

        private Node parseCall(String fn) {
            java.util.List<Node> args = new java.util.ArrayList<>();
            skipWs();
            if (this.pos < this.src.length() && this.src.charAt(this.pos) == ')') {
                this.pos++;
            } else {
                while (true) {
                    args.add(parseCompare());
                    skipWs();
                    if (this.pos < this.src.length() && this.src.charAt(this.pos) == ',') {
                        this.pos++;
                        continue;
                    }
                    expect(')');
                    break;
                }
            }
            return buildCall(fn, args);
        }

        private Node buildCall(String fn, List<Node> a) {
            switch (fn) {
                case "if":
                    need(a, 3, fn);
                    return c -> a.get(0).eval(c) != 0.0F ? a.get(1).eval(c) : a.get(2).eval(c);
                case "in": {
                    // in(x, v1, v2, ...) — set membership. Used on integer biome ids; epsilon covers float slop.
                    need(a, 2, fn);
                    return c -> {
                        float x = a.get(0).eval(c);
                        for (int i = 1; i < a.size(); i++) {
                            if (Math.abs(x - a.get(i).eval(c)) < 0.5F) {
                                return 1.0F;
                            }
                        }
                        return 0.0F;
                    };
                }
                case "smooth": {
                    // smooth(id, target, upSeconds, downSeconds) — the 2-arg (val, time) form defaults both times.
                    if (a.size() == 4) {
                        return c -> {
                            int id = Math.round(a.get(0).eval(c));
                            return owner.smoothStep(id, a.get(1).eval(c), a.get(2).eval(c), a.get(3).eval(c), c.dt);
                        };
                    }
                    need(a, 3, fn); // smooth(id, val, time) — same time both ways
                    return c -> {
                        int id = Math.round(a.get(0).eval(c));
                        float t = a.get(2).eval(c);
                        return owner.smoothStep(id, a.get(1).eval(c), t, t, c.dt);
                    };
                }
                case "clamp":
                    need(a, 3, fn);
                    return c -> Math.max(a.get(1).eval(c), Math.min(a.get(2).eval(c), a.get(0).eval(c)));
                case "min":
                    need(a, 2, fn);
                    return c -> Math.min(a.get(0).eval(c), a.get(1).eval(c));
                case "max":
                    need(a, 2, fn);
                    return c -> Math.max(a.get(0).eval(c), a.get(1).eval(c));
                case "abs":
                    need(a, 1, fn);
                    return c -> Math.abs(a.get(0).eval(c));
                case "floor":
                    need(a, 1, fn);
                    return c -> (float) Math.floor(a.get(0).eval(c));
                case "ceil":
                    need(a, 1, fn);
                    return c -> (float) Math.ceil(a.get(0).eval(c));
                case "frac":
                    need(a, 1, fn);
                    return c -> {
                        float v = a.get(0).eval(c);
                        return v - (float) Math.floor(v);
                    };
                case "sin":
                    need(a, 1, fn);
                    return c -> (float) Math.sin(a.get(0).eval(c));
                case "cos":
                    need(a, 1, fn);
                    return c -> (float) Math.cos(a.get(0).eval(c));
                case "tan":
                    need(a, 1, fn);
                    return c -> (float) Math.tan(a.get(0).eval(c));
                case "sqrt":
                    need(a, 1, fn);
                    return c -> (float) Math.sqrt(Math.max(0.0F, a.get(0).eval(c)));
                case "pow":
                    need(a, 2, fn);
                    return c -> (float) Math.pow(a.get(0).eval(c), a.get(1).eval(c));
                case "exp":
                    need(a, 1, fn);
                    return c -> (float) Math.exp(a.get(0).eval(c));
                case "log":
                    need(a, 1, fn);
                    return c -> (float) Math.log(Math.max(1.0e-9F, a.get(0).eval(c)));
                case "signum":
                case "sign":
                    need(a, 1, fn);
                    return c -> Math.signum(a.get(0).eval(c));
                default:
                    throw new RuntimeException("function '" + fn + "' unsupported");
            }
        }

        private static void need(List<Node> args, int n, String fn) {
            if (args.size() < n) {
                throw new RuntimeException(fn + " needs " + n + " args, got " + args.size());
            }
        }

        private void expect(char ch) {
            skipWs();
            if (this.pos >= this.src.length() || this.src.charAt(this.pos) != ch) {
                throw new RuntimeException("expected '" + ch + "' at " + this.pos);
            }
            this.pos++;
        }

        private void skipWs() {
            while (this.pos < this.src.length() && Character.isWhitespace(this.src.charAt(this.pos))) {
                this.pos++;
            }
        }
    }
}
