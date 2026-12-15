package com.yumelium.yumelium.shaders.pack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The OptiFine/Iris CUSTOM UNIFORM engine: parses {@code uniform.<type>.<name>} / {@code variable.<type>.<name>}
 * expressions out of the (preprocessed) shaders.properties and evaluates them once per frame on the CPU.
 *
 * <p>Three stages, each failing per definition rather than per pack:</p>
 * <ol>
 *   <li><b>Parse</b> — a recursive-descent parser turns each expression into an {@link Expr} tree (syntax only).</li>
 *   <li><b>Link</b> — every identifier is resolved ONCE, statically, to another definition, a host input or a
 *       built-in constant, and every call to a function with its arity. A definition that reads something unknown
 *       is DROPPED, and so is everything that depends on it. This is what OptiFine and Iris do (a bad expression
 *       costs that uniform, which then keeps its GLSL initializer), and it is deliberately static: the first
 *       version of this engine resolved names at run time and read unknown ones as 0, so
 *       {@code biome_category == CAT_MESA} was TRUE everywhere (0 == 0), and a definition could flicker between
 *       "valid" and "invalid" depending on which {@code if()} branch ran.</li>
 *   <li><b>Evaluate</b> — every surviving definition is evaluated exactly once per frame, in dependency order,
 *       variables included and whether or not anything read it this frame. That matters because {@code smooth()}
 *       carries state: packs build latches and "traps" out of it ({@code smooth(x, trap, trap)} with {@code trap}
 *       switching between 0 and 1e14), which are only correct if the definition keeps tracking while its consumer
 *       is not looking. (Inside one expression, {@code if()} is still lazy — see compileCall.)</li>
 * </ol>
 *
 * <p>BSL v10's lighting is dead without this engine (its {@code timeAngle} / {@code timeBrightness} /
 * {@code shadowFade} are custom uniforms), and Complementary r5.10 moved real work into it too
 * ({@code worldAgeSmooth}, which drives every time-synced animation: clouds, cloud shadows, stars, aurora).</p>
 *
 * <p><b>Reference semantics: Iris</b> (IrisFunctions / SmoothFloat / the stareval parser, read 2026-12-14) — the
 * packs this port targets are written against it — with OptiFine's documented extras accepted where they cannot
 * change what an Iris-valid expression means ({@code true}/{@code false}, {@code round}, {@code lerp},
 * {@code fract}). The points where the two differ and Iris wins: {@code smooth()} state is per call site and its
 * id is ignored; {@code &&} and {@code ||} share ONE precedence level and evaluate both operands; {@code if()}
 * evaluates only the branch it selects. Deliberate departures from Iris, all on the permissive side:</p>
 * <ul>
 *   <li>Values are untyped floats (Iris type-checks bool/int/float); a non-zero value is true.</li>
 *   <li>{@code min}/{@code max} with three or more arguments look at all of them (Iris's vararg overloads only
 *       ever read the second).</li>
 *   <li>An unknown {@code BIOME_*} name is not an error but an id no biome has — see {@link #compileIdentifier}.</li>
 *   <li>Only {@code uniform.*} definitions are offered for upload (Iris would also upload a {@code variable.*}
 *       whose name a program happens to declare).</li>
 * </ul>
 *
 * <p><b>Who owns a uniform.</b> A pack may define a custom uniform under a name the pipeline also feeds by hand
 * (Complementary's smoothed weather/eye-brightness family, {@code frameTimeSmooth}, {@code inVanillaEnd}...). The
 * engine still evaluates those, but the caller skips their upload (IrisPipeline.ENGINE_UPLOAD_EXCLUDE) — two
 * implementations must never fight over one uniform. A definition named like a host INPUT is dropped outright, as
 * in Iris ("shadows a built-in uniform"): the built-in keeps answering to that name.</p>
 */
public final class CustomUniforms {

    /** Declared GLSL type of a definition; decides how many components it has and how the value is uploaded. */
    public enum Type {
        FLOAT(1), INT(1), BOOL(1), VEC2(2), VEC3(3), VEC4(4);

        public final int size;

        Type(int size) {
            this.size = size;
        }

        static Type of(String name) {
            switch (name) {
                case "float": return FLOAT;
                case "int":   return INT;
                case "bool":  return BOOL;
                case "vec2":  return VEC2;
                case "vec3":  return VEC3;
                case "vec4":  return VEC4;
                default:      return null;
            }
        }
    }

    /** One evaluated {@code uniform.*}: its name, declared type and current component values. */
    public static final class Value {
        public final String name;
        public final Type type;
        /** {@code type.size} components, rewritten in place every frame. */
        public final float[] v;

        Value(String name, Type type, float[] v) {
            this.name = name;
            this.type = type;
            this.v = v;
        }
    }

    /**
     * The host's side of the expression vocabulary: named scalar inputs (and constants), written by the pipeline
     * and read by the engine through slots resolved at link time.
     *
     * <p>The set of names registered here when a pack is parsed IS the vocabulary — an identifier that is neither
     * a pack definition nor a name in this table invalidates the definition that reads it. Register first (call the
     * same fill routine once before {@link CustomUniforms#parse}), then refresh the values every frame. Names are
     * registered on first {@code set}; refreshing costs one hash lookup per scalar (two per vector: the component
     * names are cached) and allocates nothing.</p>
     */
    public static final class Inputs {
        private final Map<String, Integer> slots = new HashMap<>();
        /** Vector input name → its component slot names ({@code name.x} ...), built once per name. */
        private final Map<String, String[]> vectors = new HashMap<>();
        private float[] values = new float[128];

        public void set(String name, float value) {
            Integer slot = this.slots.get(name);
            if (slot == null) {
                slot = this.slots.size();
                this.slots.put(name, slot);
                if (slot >= this.values.length) {
                    this.values = java.util.Arrays.copyOf(this.values, this.values.length * 2);
                }
            }
            this.values[slot] = value;
        }

        public void set(String name, boolean value) {
            set(name, value ? 1.0F : 0.0F);
        }

        /** Registers {@code name.x} / {@code name.y} ({@code .r/.g} and {@code .s/.t} resolve to the same slots). */
        public void setVec2(String name, float x, float y) {
            String[] c = components(name);
            set(c[0], x);
            set(c[1], y);
        }

        /** Registers {@code name.x/.y/.z} ({@code .r/.g/.b} and {@code .s/.t/.p} resolve to the same slots). */
        public void setVec3(String name, float x, float y, float z) {
            String[] c = components(name);
            set(c[0], x);
            set(c[1], y);
            set(c[2], z);
        }

        private String[] components(String name) {
            String[] c = this.vectors.get(name);
            if (c == null) {
                c = new String[]{name + ".x", name + ".y", name + ".z"};
                this.vectors.put(name, c);
            }
            return c;
        }

        public int size() {
            return this.slots.size();
        }

        /** @return whether {@code name} is something the host supplies: a scalar input or a vector one as a whole. */
        boolean owns(String name) {
            return this.slots.containsKey(name) || this.vectors.containsKey(name);
        }

        /** @return the slot of {@code name}, trying the {@code xyzw} spelling of an {@code rgba}/{@code stpq}
         * component suffix as well, or -1 when the host supplies no such input. */
        int slot(String name) {
            Integer slot = this.slots.get(name);
            if (slot == null) {
                String canonical = canonicalComponent(name);
                if (canonical != null) {
                    slot = this.slots.get(canonical);
                }
            }
            return slot == null ? -1 : slot;
        }

        float at(int slot) {
            return this.values[slot];
        }
    }

    /** {@code skyColor.r} → {@code skyColor.x}; null when the name carries no rgba/stpq component suffix. */
    private static String canonicalComponent(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot != name.length() - 2) {
            return null;
        }
        int index = componentIndex(name.charAt(dot + 1));
        char own = name.charAt(dot + 1);
        if (index < 0 || own == "xyzw".charAt(index)) {
            return null;
        }
        return name.substring(0, dot + 1) + "xyzw".charAt(index);
    }

    /** Component letter → index (x/r/s = 0 ... w/a/q = 3), or -1. */
    private static int componentIndex(char letter) {
        switch (letter) {
            case 'x': case 'r': case 's': return 0;
            case 'y': case 'g': case 't': return 1;
            case 'z': case 'b': case 'p': return 2;
            case 'w': case 'a': case 'q': return 3;
            default: return -1;
        }
    }

    // --- definitions ------------------------------------------------------------------------------------------------

    private static final int STATE_NEW = 0, STATE_LINKING = 1, STATE_OK = 2, STATE_DROPPED = 3;

    private static final class Def {
        final String key;       // the full property key, for messages
        final String name;
        final Type type;
        final boolean uploaded; // uniform.* = uploaded to programs; variable.* = private intermediate
        final Expr[] source;    // one expression per component
        Node[] nodes;           // linked form of `source`
        final float[] value;
        int state = STATE_NEW;
        long evaluatedFrame = -1L;

        Def(String key, String name, Type type, boolean uploaded, Expr[] source) {
            this.key = key;
            this.name = name;
            this.type = type;
            this.uploaded = uploaded;
            this.source = source;
            this.value = new float[type.size];
        }
    }

    /** A linked, directly evaluable expression. */
    private interface Node {
        float eval(Ctx c);
    }

    /** Per-frame evaluation context. */
    private static final class Ctx {
        Inputs inputs;
        float dt;
        long frame;
    }

    private final Map<String, Def> defs;
    private final List<Def> evaluationOrder = new ArrayList<>();
    private final List<Value> values = new ArrayList<>();
    private final Ctx ctx = new Ctx();
    private final java.util.Set<String> warned = new java.util.HashSet<>();
    private Inputs vocabulary;
    private long frame;

    private CustomUniforms(Map<String, Def> defs) {
        this.defs = defs;
    }

    public static CustomUniforms empty() {
        return new CustomUniforms(java.util.Collections.emptyMap());
    }

    /**
     * Parses and links every {@code uniform.<type>.<name>} / {@code variable.<type>.<name>} entry of the (already
     * preprocessed + option-macro-substituted) shaders.properties map.
     *
     * @param vocabulary the host inputs, with every name the host will ever supply ALREADY registered
     */
    public static CustomUniforms parse(Map<String, String> props, Inputs vocabulary) {
        Map<String, Def> defs = new LinkedHashMap<>();
        CustomUniforms engine = new CustomUniforms(defs);
        engine.vocabulary = vocabulary;
        int declared = 0;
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
            declared++;
            String name = rest.substring(dot + 1).trim();
            Type type = Type.of(rest.substring(0, dot).trim());
            if (type == null) {
                engine.warnOnce("'" + key + "' dropped: type '" + rest.substring(0, dot) + "' is not supported");
                continue;
            }
            if (defs.containsKey(name)) {
                engine.warnOnce("'" + key + "' dropped: '" + name + "' is already defined (the first definition wins)");
                continue;
            }
            // Scalar inputs, vector inputs as a whole (`cameraPosition`, which only exists as component slots) and
            // the built-in constants: a definition under any of these names would be resolved BEFORE the built-in
            // by every other expression, and uploaded over the host's own uniform of that name.
            if ((vocabulary != null && vocabulary.owns(name)) || isBuiltInConstant(name)) {
                engine.warnOnce("'" + key + "' dropped: '" + name + "' is a built-in input and cannot be redefined");
                continue;
            }
            try {
                Expr expr = new Parser(e.getValue()).parseFully();
                defs.put(name, new Def(key, name, type, isUniform, splitComponents(expr, type)));
            } catch (RuntimeException ex) {
                engine.warnOnce("'" + key + "' dropped: cannot parse `" + e.getValue() + "` (" + ex.getMessage() + ")");
            }
        }
        // Link in file order; a definition pulls the ones it reads in ahead of itself, so the evaluation order is a
        // valid dependency order whatever order the pack wrote them in.
        for (Def def : defs.values()) {
            engine.link(def);
        }
        int uniforms = 0;
        int variables = 0;
        for (Def def : engine.evaluationOrder) {
            if (def.uploaded) {
                uniforms++;
                engine.values.add(new Value(def.name, def.type, def.value));
            } else {
                variables++;
            }
        }
        if (declared > 0) {
            me.jellysquid.mods.sodium.client.SodiumClientMod.logger().info(
                    "[Iris] custom uniform engine: " + uniforms + " uniforms + " + variables + " variables active"
                            + " (" + (declared - uniforms - variables) + " of " + declared + " declarations dropped)");
        }
        return engine;
    }

    private static boolean isBuiltInConstant(String name) {
        return "pi".equals(name) || "true".equals(name) || "false".equals(name);
    }

    /** A vecN definition must be a {@code vecN(...)} constructor with N scalar arguments; a scalar one is itself. */
    private static Expr[] splitComponents(Expr expr, Type type) {
        if (type.size == 1) {
            return new Expr[]{expr};
        }
        String ctor = "vec" + type.size;
        if (expr instanceof Call && ((Call) expr).fn.equals(ctor) && ((Call) expr).args.size() == type.size) {
            return ((Call) expr).args.toArray(new Expr[0]);
        }
        throw new RuntimeException("a " + ctor + " definition must be " + ctor + "(...) with " + type.size + " scalar arguments");
    }

    /** Resolves a definition's identifiers and calls. Drops it (with one log line naming the reason) on failure. */
    private void link(Def def) {
        if (def.state != STATE_NEW) {
            return;
        }
        def.state = STATE_LINKING;
        try {
            Node[] nodes = new Node[def.source.length];
            for (int i = 0; i < nodes.length; i++) {
                nodes[i] = compile(def.source[i]);
            }
            def.nodes = nodes;
            def.state = STATE_OK;
            this.evaluationOrder.add(def);
        } catch (RuntimeException ex) {
            def.state = STATE_DROPPED;
            warnOnce("'" + def.key + "' dropped: " + ex.getMessage()
                    + (def.uploaded ? " — the uniform keeps its GLSL default" : ""));
        }
    }

    public boolean isEmpty() {
        return this.evaluationOrder.isEmpty();
    }

    /**
     * Evaluates every definition once for this frame.
     *
     * @param inputs the table that was passed to {@link #parse}, refreshed for this frame
     * @param dt     seconds since the previous call (clamped by the caller); drives {@code smooth()}
     */
    public void evaluateFrame(Inputs inputs, float dt) {
        if (this.evaluationOrder.isEmpty()) {
            return;
        }
        this.ctx.inputs = inputs;
        this.ctx.dt = dt;
        this.ctx.frame = ++this.frame;
        for (int i = 0, n = this.evaluationOrder.size(); i < n; i++) {
            evaluate(this.evaluationOrder.get(i), this.ctx);
        }
    }

    private static void evaluate(Def def, Ctx c) {
        if (def.evaluatedFrame == c.frame) {
            return;
        }
        def.evaluatedFrame = c.frame; // set first: evaluation order is a dependency order, so this cannot recurse
        for (int i = 0; i < def.nodes.length; i++) {
            float v = def.nodes[i].eval(c);
            // Coerce to the DECLARED type here, once, so an expression that reads this definition and the GLSL
            // uniform it is uploaded to can never see two different values (an `int` holding 3.5 for one, 4 for
            // the other). Truncation is Iris's float→int cast.
            if (def.type == Type.BOOL) {
                v = v != 0.0F ? 1.0F : 0.0F;
            } else if (def.type == Type.INT) {
                v = (float) (int) v;
            }
            def.value[i] = v;
        }
    }

    /** The evaluated {@code uniform.*} definitions (dependency order). The {@link Value#v} arrays are live. */
    public List<Value> values() {
        return this.values;
    }

    private void warnOnce(String msg) {
        if (this.warned.add(msg)) {
            me.jellysquid.mods.sodium.client.SodiumClientMod.logger().warn("[Iris] custom uniforms: " + msg);
        }
    }

    // --- smooth() ---------------------------------------------------------------------------------------------------

    /**
     * One {@code smooth()} call site's state. State is per CALL SITE, not per id: the optional leading id exists
     * for OptiFine, where it keys a shared table, but Iris-era packs reuse ids freely across unrelated definitions
     * (Complementary r5.10: 1, 4, 55 and 206 each appear twice), which a shared table turns into two targets
     * fighting over one value.
     */
    private static final class Smoother {
        private float value;
        private boolean initialized;

        /**
         * Exponential chase toward {@code target}. {@code fadeSeconds} follows Iris: it is ten times the half-life,
         * i.e. the value covers half the remaining distance every {@code fadeSeconds / 10} seconds and is within
         * 0.1% of the target after {@code fadeSeconds}. A fade time of 0 snaps; the very first evaluation snaps too,
         * so a world entered in daylight does not fade its biome and brightness flags in from zero.
         */
        float update(float target, float fadeUpSeconds, float fadeDownSeconds, float dt) {
            if (!this.initialized || target != target) { // (NaN target: do not let it poison the state)
                if (target == target) {
                    this.value = target;
                    this.initialized = true;
                }
                return this.value;
            }
            float fade = target > this.value ? fadeUpSeconds : fadeDownSeconds;
            if (!(fade > 0.0F)) {
                this.value = target;
                return target;
            }
            // Iris's exact form — a float weight, then a lerp — rather than the algebraically equal
            // `target + (value - target) * keep`: with a "frozen" fade of 1e14 the weight is exactly 0.0f, so the
            // value is preserved bit for bit, however many frames a latch has to hold.
            float alpha = 1.0F - (float) Math.exp(-LN_2 * dt / (fade * HALF_LIFE_PER_FADE_SECOND));
            this.value = (1.0F - alpha) * this.value + alpha * target;
            return this.value;
        }
    }

    private static final double LN_2 = Math.log(2.0);
    /** Iris measures {@code smooth()} times in tenths of a half-life (see {@link Smoother#update}). */
    private static final double HALF_LIFE_PER_FADE_SECOND = 0.1;

    // --- expression tree (syntax) -----------------------------------------------------------------------------------

    private abstract static class Expr {
    }

    /** A number LITERAL. Being one (rather than an expression) is what makes a leading smooth() argument an id. */
    private static final class Num extends Expr {
        final float value;

        Num(float value) {
            this.value = value;
        }
    }

    private static final class Ident extends Expr {
        final String name;

        Ident(String name) {
            this.name = name;
        }
    }

    private static final class Unary extends Expr {
        final char op;
        final Expr operand;

        Unary(char op, Expr operand) {
            this.op = op;
            this.operand = operand;
        }
    }

    private static final class Binary extends Expr {
        final String op;
        final Expr left, right;

        Binary(String op, Expr left, Expr right) {
            this.op = op;
            this.left = left;
            this.right = right;
        }
    }

    private static final class Call extends Expr {
        final String fn;
        final List<Expr> args;

        Call(String fn, List<Expr> args) {
            this.fn = fn;
            this.args = args;
        }
    }

    // --- linker (semantics) -----------------------------------------------------------------------------------------

    private Node compile(Expr e) {
        if (e instanceof Num) {
            final float v = ((Num) e).value;
            return c -> v;
        }
        if (e instanceof Ident) {
            return compileIdentifier(((Ident) e).name);
        }
        if (e instanceof Unary) {
            final Node n = compile(((Unary) e).operand);
            switch (((Unary) e).op) {
                case '-': return c -> -n.eval(c);
                case '!': return c -> n.eval(c) != 0.0F ? 0.0F : 1.0F;
                default:  return n; // unary plus
            }
        }
        if (e instanceof Binary) {
            return compileBinary((Binary) e);
        }
        Call call = (Call) e;
        return compileCall(call.fn, call.args);
    }

    /**
     * The value of a {@code BIOME_*} name no registered biome answers to. Deliberately NOT -1: that is what the
     * registry returns as the id of a biome object that is not registered at all, so {@code in(biome, BIOME_X)}
     * would turn true for every missing name the moment a misbehaving mod handed the world such a biome. Finite on
     * purpose too — NaN would never compare equal either, but it spreads through arithmetic into smooth() state.
     */
    private static final float NO_SUCH_BIOME = -1.0e9F;

    /**
     * Resolves a name, in this order: another definition (or one component of a vector definition), a host input,
     * a built-in constant. Anything else is an error that drops the definition — with ONE exception: an unknown
     * {@code BIOME_*} name becomes {@link #NO_SUCH_BIOME}, an id no biome has. Iris would drop such a definition
     * too (its BIOME_ names are macros generated from the running version's biome registry), but there the pack
     * has already picked the right names for the version through {@code #if MC_VERSION}. Here a modern pack meets
     * a 1.12.2 registry, and "is the eye in a lush cave / on the small End islands?" has a perfectly good answer:
     * no. Dropping the whole uniform instead would also discard the biomes in the same list that DO exist.
     */
    private Node compileIdentifier(String name) {
        // 1. another definition (a definition can never share a name with a host input — parse() rejects that)
        Def target = this.defs.get(name);
        int component = 0;
        if (target == null) {
            // ... or one component of a vector definition: `viewSize.x`
            int dot = name.lastIndexOf('.');
            if (dot > 0 && dot == name.length() - 2) {
                Def base = this.defs.get(name.substring(0, dot));
                int index = componentIndex(name.charAt(dot + 1));
                if (base != null && index >= 0 && index < base.type.size && base.type.size > 1) {
                    target = base;
                    component = index;
                }
            }
        } else if (target.type.size > 1) {
            throw new RuntimeException("'" + name + "' is a " + target.type.name().toLowerCase(java.util.Locale.ROOT)
                    + " and needs a component (.x/.y...)");
        }
        if (target != null) {
            if (target.state == STATE_LINKING) {
                throw new RuntimeException("it depends on itself through '" + name + "'");
            }
            link(target);
            if (target.state != STATE_OK) {
                throw new RuntimeException("it reads '" + target.name + "', which was dropped");
            }
            final Def def = target;
            final int index = component;
            return c -> {
                evaluate(def, c);
                return def.value[index];
            };
        }
        // 2. a host input
        final int slot = this.vocabulary == null ? -1 : this.vocabulary.slot(name);
        if (slot >= 0) {
            return c -> c.inputs.at(slot);
        }
        // 3. a built-in constant
        switch (name) {
            case "pi":    return c -> (float) Math.PI;
            case "true":  return c -> 1.0F;
            case "false": return c -> 0.0F;
            default:
                if (name.startsWith("BIOME_")) {
                    return c -> NO_SUCH_BIOME; // a biome this Minecraft version does not have: never the current one
                }
                throw new RuntimeException("unknown identifier '" + name + "'");
        }
    }

    private Node compileBinary(Binary b) {
        final Node l = compile(b.left);
        final Node r = compile(b.right);
        switch (b.op) {
            case "+":  return c -> l.eval(c) + r.eval(c);
            case "-":  return c -> l.eval(c) - r.eval(c);
            case "*":  return c -> l.eval(c) * r.eval(c);
            case "/":  return c -> {
                float d = r.eval(c);
                return d == 0.0F ? 0.0F : l.eval(c) / d; // a 0 divisor must not seed NaN/Inf into smooth() state
            };
            case "%":  return c -> {
                float d = r.eval(c);
                return d == 0.0F ? 0.0F : l.eval(c) % d;
            };
            case ">=": return c -> l.eval(c) >= r.eval(c) ? 1.0F : 0.0F;
            case "<=": return c -> l.eval(c) <= r.eval(c) ? 1.0F : 0.0F;
            case ">":  return c -> l.eval(c) > r.eval(c) ? 1.0F : 0.0F;
            case "<":  return c -> l.eval(c) < r.eval(c) ? 1.0F : 0.0F;
            case "==": return c -> l.eval(c) == r.eval(c) ? 1.0F : 0.0F;
            case "!=": return c -> l.eval(c) != r.eval(c) ? 1.0F : 0.0F;
            // Both operands are always evaluated — no short circuit, as in Iris (its and/or are plain two-boolean
            // functions). Only observable through a smooth() inside an operand, which therefore keeps tracking.
            case "&&": return c -> (l.eval(c) != 0.0F) & (r.eval(c) != 0.0F) ? 1.0F : 0.0F;
            case "||": return c -> (l.eval(c) != 0.0F) | (r.eval(c) != 0.0F) ? 1.0F : 0.0F;
            default:
                throw new RuntimeException("operator '" + b.op + "' is not supported");
        }
    }

    private Node compileCall(String fn, List<Expr> args) {
        if ("smooth".equals(fn)) {
            return compileSmooth(args);
        }
        final Node[] a = new Node[args.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = compile(args.get(i));
        }
        switch (fn) {
            case "if": {
                // if(cond, value, [cond2, value2, ...,] otherwise)
                if (a.length < 3 || (a.length & 1) == 0) {
                    throw new RuntimeException("if() takes an odd number of arguments, at least 3; got " + a.length);
                }
                return c -> {
                    // Lazy, as in OptiFine and Iris: conditions in order, and ONLY the selected value is evaluated.
                    // A smooth() inside a branch that is not taken therefore stands still and resumes from where it
                    // was — packs lean on that (`if(isEyeInWater == 0, 1.0 - smooth(...), 0.0)` must not track the
                    // darkness under water). State that has to keep running goes in its own variable.* definition.
                    for (int i = 0; i + 1 < a.length; i += 2) {
                        if (a[i].eval(c) != 0.0F) {
                            return a[i + 1].eval(c);
                        }
                    }
                    return a[a.length - 1].eval(c);
                };
            }
            case "in": {
                // in(x, v1, v2, ...) — exact equality, as in Iris. The operands are ids held in floats, which are
                // exact far beyond any id range.
                atLeast(a, 2, fn);
                return c -> {
                    float x = a[0].eval(c);
                    for (int i = 1; i < a.length; i++) {
                        if (x == a[i].eval(c)) {
                            return 1.0F;
                        }
                    }
                    return 0.0F;
                };
            }
            case "between":
                exactly(a, 3, fn);
                return c -> {
                    float x = a[0].eval(c);
                    return x >= a[1].eval(c) && x <= a[2].eval(c) ? 1.0F : 0.0F;
                };
            case "equals":
                // equals(x, y, epsilon)
                exactly(a, 3, fn);
                return c -> Math.abs(a[0].eval(c) - a[1].eval(c)) <= a[2].eval(c) ? 1.0F : 0.0F;
            case "clamp":
                exactly(a, 3, fn);
                return c -> Math.max(a[1].eval(c), Math.min(a[2].eval(c), a[0].eval(c)));
            case "min":
                atLeast(a, 2, fn);
                return c -> {
                    float m = a[0].eval(c);
                    for (int i = 1; i < a.length; i++) {
                        m = Math.min(m, a[i].eval(c));
                    }
                    return m;
                };
            case "max":
                atLeast(a, 2, fn);
                return c -> {
                    float m = a[0].eval(c);
                    for (int i = 1; i < a.length; i++) {
                        m = Math.max(m, a[i].eval(c));
                    }
                    return m;
                };
            case "abs":
                exactly(a, 1, fn);
                return c -> Math.abs(a[0].eval(c));
            case "floor":
                exactly(a, 1, fn);
                return c -> (float) Math.floor(a[0].eval(c));
            case "ceil":
                exactly(a, 1, fn);
                return c -> (float) Math.ceil(a[0].eval(c));
            case "round":
                exactly(a, 1, fn);
                return c -> (float) Math.floor(a[0].eval(c) + 0.5F);
            case "frac":
            case "fract":
                exactly(a, 1, fn);
                return c -> {
                    float v = a[0].eval(c);
                    return v - (float) Math.floor(v);
                };
            case "fmod":
                // Floor modulo: the result takes the sign of the divisor (unlike the truncating `%`). Iris's exact
                // form — `x - d * floor(x / d)` rounds to d itself for a tiny negative x, outside [0, d).
                exactly(a, 2, fn);
                return c -> {
                    float d = a[1].eval(c);
                    if (d == 0.0F) {
                        return 0.0F;
                    }
                    return (a[0].eval(c) % d + d) % d;
                };
            case "sin":
                exactly(a, 1, fn);
                return c -> (float) Math.sin(a[0].eval(c));
            case "cos":
                exactly(a, 1, fn);
                return c -> (float) Math.cos(a[0].eval(c));
            case "tan":
                exactly(a, 1, fn);
                return c -> (float) Math.tan(a[0].eval(c));
            case "asin":
                exactly(a, 1, fn);
                return c -> (float) Math.asin(Math.max(-1.0F, Math.min(1.0F, a[0].eval(c))));
            case "acos":
                exactly(a, 1, fn);
                return c -> (float) Math.acos(Math.max(-1.0F, Math.min(1.0F, a[0].eval(c))));
            case "atan":
                if (a.length == 2) { // Iris: atan(y, x)
                    return c -> (float) Math.atan2(a[0].eval(c), a[1].eval(c));
                }
                exactly(a, 1, fn);
                return c -> (float) Math.atan(a[0].eval(c));
            case "atan2":
                exactly(a, 2, fn);
                return c -> (float) Math.atan2(a[0].eval(c), a[1].eval(c));
            case "torad":
            case "radians":
                exactly(a, 1, fn);
                return c -> (float) Math.toRadians(a[0].eval(c));
            case "todeg":
            case "degrees":
                exactly(a, 1, fn);
                return c -> (float) Math.toDegrees(a[0].eval(c));
            case "mix":
                // Iris: mix(x, y, a) = x + (y - x) * a
                exactly(a, 3, fn);
                return c -> {
                    float x = a[0].eval(c);
                    return x + (a[1].eval(c) - x) * a[2].eval(c);
                };
            case "lerp":
                // OptiFine: lerp(k, x, y) — the weight comes FIRST
                exactly(a, 3, fn);
                return c -> {
                    float x = a[1].eval(c);
                    return x + (a[2].eval(c) - x) * a[0].eval(c);
                };
            case "edge":
                // Iris: edge(edge, x) = x < edge ? 0 : 1
                exactly(a, 2, fn);
                return c -> a[1].eval(c) < a[0].eval(c) ? 0.0F : 1.0F;
            case "sqrt":
                exactly(a, 1, fn);
                return c -> (float) Math.sqrt(Math.max(0.0F, a[0].eval(c)));
            case "pow":
                exactly(a, 2, fn);
                return c -> (float) Math.pow(a[0].eval(c), a[1].eval(c));
            case "exp":
                exactly(a, 1, fn);
                return c -> (float) Math.exp(a[0].eval(c));
            case "exp2":
                exactly(a, 1, fn);
                return c -> (float) Math.pow(2.0, a[0].eval(c));
            case "exp10":
                exactly(a, 1, fn);
                return c -> (float) Math.pow(10.0, a[0].eval(c));
            case "log":
                if (a.length == 2) { // Iris: log(base, x)
                    return c -> (float) (Math.log(Math.max(1.0e-9F, a[1].eval(c)))
                            / Math.log(Math.max(1.0e-9F, a[0].eval(c))));
                }
                exactly(a, 1, fn);
                return c -> (float) Math.log(Math.max(1.0e-9F, a[0].eval(c)));
            case "log2":
                exactly(a, 1, fn);
                return c -> (float) (Math.log(Math.max(1.0e-9F, a[0].eval(c))) / LN_2);
            case "log10":
                exactly(a, 1, fn);
                return c -> (float) Math.log10(Math.max(1.0e-9F, a[0].eval(c)));
            case "signum":
            case "sign":
                exactly(a, 1, fn);
                return c -> Math.signum(a[0].eval(c));
            case "random":
                // random() in [0, 1); Iris also has random(min, max)
                if (a.length == 2) {
                    return c -> {
                        float lo = a[0].eval(c);
                        return lo + (a[1].eval(c) - lo) * java.util.concurrent.ThreadLocalRandom.current().nextFloat();
                    };
                }
                exactly(a, 0, fn);
                return c -> java.util.concurrent.ThreadLocalRandom.current().nextFloat();
            default:
                throw new RuntimeException("function '" + fn + "' is not supported");
        }
    }

    /**
     * {@code smooth([id,] value [, fadeUp [, fadeDown]])} — Iris's six overloads. The id is recognised and ignored
     * (state is per call site, see {@link Smoother}). What makes a leading argument an id is being a number LITERAL:
     * {@code smooth(4, x, 5)} is (id, value, fade) while {@code smooth(x, 1.0, 1.0)} is (value, up, down). Four
     * arguments only exist in the id form. Fade times default to 1, and the down time to the up time.
     */
    private Node compileSmooth(List<Expr> args) {
        int n = args.size();
        if (n < 1 || n > 4) {
            throw new RuntimeException("smooth() takes 1 to 4 arguments, got " + n);
        }
        boolean leadingId = n >= 2 && args.get(0) instanceof Num;
        if (n == 4 && !leadingId) {
            throw new RuntimeException("smooth() with 4 arguments is (id, value, fadeUp, fadeDown) and the id must be a number literal");
        }
        int first = leadingId ? 1 : 0;
        final Node value = compile(args.get(first));
        final Node up = n > first + 1 ? compile(args.get(first + 1)) : null;
        final Node down = n > first + 2 ? compile(args.get(first + 2)) : null;
        final Smoother state = new Smoother();
        return c -> {
            float fadeUp = up == null ? 1.0F : up.eval(c);
            float fadeDown = down == null ? fadeUp : down.eval(c);
            return state.update(value.eval(c), fadeUp, fadeDown, c.dt);
        };
    }

    private static void exactly(Node[] args, int n, String fn) {
        if (args.length != n) {
            throw new RuntimeException(fn + "() takes " + n + " argument" + (n == 1 ? "" : "s") + ", got " + args.length);
        }
    }

    private static void atLeast(Node[] args, int n, String fn) {
        if (args.length < n) {
            throw new RuntimeException(fn + "() takes at least " + n + " arguments, got " + args.length);
        }
    }

    // --- parser -----------------------------------------------------------------------------------------------------

    /**
     * Recursive descent, loosest binding first: logical ({@code &&} and {@code ||}) → comparison → additive →
     * multiplicative → unary → primary. Binary operators of one level associate to the left.
     *
     * <p>{@code &&} and {@code ||} share ONE level, as in Iris's parser: {@code a || b && c} is
     * {@code (a || b) && c}, not C's {@code a || (b && c)}. A pack that mixes them without parentheses gets what it
     * gets on Iris.</p>
     */
    private static final class Parser {
        private final String src;
        private int pos;

        Parser(String src) {
            this.src = src;
        }

        Expr parseFully() {
            Expr e = parseLogical();
            skipWs();
            if (this.pos < this.src.length()) {
                throw new RuntimeException("unexpected '" + this.src.charAt(this.pos) + "' at " + this.pos);
            }
            return e;
        }

        private Expr parseLogical() {
            Expr e = parseCompare();
            while (true) {
                if (eat("&&")) {
                    e = new Binary("&&", e, parseCompare());
                } else if (eat("||")) {
                    e = new Binary("||", e, parseCompare());
                } else {
                    return e;
                }
            }
        }

        private Expr parseCompare() {
            Expr e = parseAdditive();
            while (true) {
                String op = eat(">=") ? ">=" : eat("<=") ? "<=" : eat("==") ? "==" : eat("!=") ? "!="
                        : eat(">") ? ">" : eat("<") ? "<" : null;
                if (op == null) {
                    return e;
                }
                e = new Binary(op, e, parseAdditive());
            }
        }

        private Expr parseAdditive() {
            Expr e = parseMultiplicative();
            while (true) {
                if (eat("+")) {
                    e = new Binary("+", e, parseMultiplicative());
                } else if (eat("-")) {
                    e = new Binary("-", e, parseMultiplicative());
                } else {
                    return e;
                }
            }
        }

        private Expr parseMultiplicative() {
            Expr e = parseUnary();
            while (true) {
                if (eat("*")) {
                    e = new Binary("*", e, parseUnary());
                } else if (eat("/")) {
                    e = new Binary("/", e, parseUnary());
                } else if (eat("%")) {
                    e = new Binary("%", e, parseUnary());
                } else {
                    return e;
                }
            }
        }

        private Expr parseUnary() {
            skipWs();
            if (this.pos < this.src.length()) {
                char ch = this.src.charAt(this.pos);
                // `!` is a negation only when it is not the start of `!=` (which cannot begin an operand anyway).
                if (ch == '-' || ch == '+' || (ch == '!' && !this.src.startsWith("!=", this.pos))) {
                    this.pos++;
                    return new Unary(ch, parseUnary());
                }
            }
            return parsePrimary();
        }

        private Expr parsePrimary() {
            skipWs();
            if (this.pos >= this.src.length()) {
                throw new RuntimeException("unexpected end of expression");
            }
            char ch = this.src.charAt(this.pos);
            if (ch == '(') {
                this.pos++;
                Expr e = parseLogical();
                expect(')');
                return e;
            }
            if (Character.isDigit(ch) || ch == '.') {
                return parseNumber();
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
                    return new Call(ident, parseArguments());
                }
                // Dotted member access (cameraPosition.y) stays one name: it is resolved as a whole at link time.
                return new Ident(ident);
            }
            throw new RuntimeException("unexpected '" + ch + "' at " + this.pos);
        }

        /**
         * {@code 12}, {@code 1.5}, {@code .5}, {@code 1e14}, {@code 2.5E-3}, each with an optional f/F suffix. Plain
         * decimal only: Iris additionally reads a leading {@code 0} as octal ({@code 010} = 8) and accepts
         * {@code 0x}/{@code 0b}; no pack relies on that, and reading {@code 010} as ten is the kinder mistake.
         */
        private Expr parseNumber() {
            int start = this.pos;
            while (this.pos < this.src.length() && Character.isDigit(this.src.charAt(this.pos))) {
                this.pos++;
            }
            if (this.pos < this.src.length() && this.src.charAt(this.pos) == '.') {
                this.pos++;
                while (this.pos < this.src.length() && Character.isDigit(this.src.charAt(this.pos))) {
                    this.pos++;
                }
            }
            if (this.pos < this.src.length() && (this.src.charAt(this.pos) == 'e' || this.src.charAt(this.pos) == 'E')) {
                int mark = this.pos;
                this.pos++;
                if (this.pos < this.src.length() && (this.src.charAt(this.pos) == '+' || this.src.charAt(this.pos) == '-')) {
                    this.pos++;
                }
                if (this.pos < this.src.length() && Character.isDigit(this.src.charAt(this.pos))) {
                    while (this.pos < this.src.length() && Character.isDigit(this.src.charAt(this.pos))) {
                        this.pos++;
                    }
                } else {
                    this.pos = mark; // not an exponent after all
                }
            }
            String text = this.src.substring(start, this.pos);
            if (this.pos < this.src.length() && (this.src.charAt(this.pos) == 'f' || this.src.charAt(this.pos) == 'F')) {
                this.pos++;
            }
            try {
                return new Num(Float.parseFloat(text));
            } catch (NumberFormatException ex) {
                throw new RuntimeException("bad number '" + text + "'");
            }
        }

        private List<Expr> parseArguments() {
            List<Expr> args = new ArrayList<>();
            skipWs();
            if (this.pos < this.src.length() && this.src.charAt(this.pos) == ')') {
                this.pos++;
                return args;
            }
            while (true) {
                args.add(parseLogical());
                skipWs();
                if (this.pos < this.src.length() && this.src.charAt(this.pos) == ',') {
                    this.pos++;
                    continue;
                }
                expect(')');
                return args;
            }
        }

        private static boolean isIdentChar(char ch) {
            return Character.isLetterOrDigit(ch) || ch == '_' || ch == '.';
        }

        /**
         * Consumes {@code token} if it is next (after whitespace). Callers try the two-character operators before
         * their one-character prefixes ({@code >=} before {@code >}); a lone {@code &}, {@code |} or {@code =} is
         * never consumed and ends up as "unexpected character", which drops the definition.
         */
        private boolean eat(String token) {
            skipWs();
            if (!this.src.startsWith(token, this.pos)) {
                return false;
            }
            this.pos += token.length();
            return true;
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
