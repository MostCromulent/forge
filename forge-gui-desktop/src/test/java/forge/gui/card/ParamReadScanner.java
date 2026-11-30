package forge.gui.card;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;
import org.objectweb.asm.tree.analysis.Value;

/**
 * Finds the card-script params the engine reads by looking at its bytecode, without loading any class.
 * {@code sa.getParam("NumCards")} compiles to {@code ldc "NumCards"} followed by the call, so the
 * constant in the key position of a param accessor call is a param. The call also names the receiver's
 * type, which says whose param it is: {@code t.getParam("Destination")} on a Trigger reads a trigger
 * param even inside AbilityUtils. Methods that pass one of their own String arguments on to the key
 * position, such as {@code getDefinedPlayersOrTargeted(sa, "TokenOwner")}, become accessors too.
 *
 * ASM's {@link Analyzer} works out what each call receives: the operand stack at every instruction, with
 * {@link Tracker} tagging the values the scan follows (constants, the method's own String parameters, param
 * reads, String fields, returned values, param maps). Keys held in non-constant fields or built at runtime are
 * missed.
 */
final class ParamReadScanner {

    enum Kind { READ, VALID, WRITE, SVAR, RESTRICTION }

    /** Whose param a read is, from the receiver's type. ANY: a CardTraitBase or similar, could be any. */
    enum Context { ABILITY, TRIGGER, STATIC, REPLACEMENT, ANY }

    /**
     * One param name passed to an accessor by a method ("forge/game/Foo.bar(desc)") of a class. {@code own}
     * is false for {@code x.getParam("X")} on a local or a returned value, such as another ability on the
     * stack or a sub-ability, rather than on one of the method's parameters (or a SAME_ABILITY call on one).
     * {@code apiChecked} is true for a read in a range {@link #apiChecked} finds.
     */
    record Read(String cls, String method, Kind kind, Context context, String name, boolean own,
                boolean apiChecked) { }

    /** The value a param read returned, while it is pending: followed to see whether it reaches a restriction matcher. */
    private record ParamValue(String name, Context context, boolean own, String cls, String method) { }
    /** The value of a field, while it is pending: resolved to what the engine stores in it. */
    private record FieldValue(String field) { }
    /**
     * What a String-returning engine method returned, while it is pending: resolved to what it returns. Where it
     * returns its own parameter (applyTextChange(valid)), that is the tracked value passed in, if any.
     */
    private record ReturnValue(String method, Object passed) { }
    /** A method's n-th String parameter, outside the method: where a value enters it. */
    private record ParamOf(String method, int index) { }
    /** Field writes and returns are kept as calls to these pseudo targets, with the value written or returned. */
    private static final String STORE = "=store:", RETURN = "=return.r()V", PSEUDO_END = "()V";
    /** A lambda's captured values passed to the method it runs; other analyses skip these calls. */
    private static final String LAMBDA = "=lambda:";
    /**
     * A value made from a tracked one (valid.replace(...), valid.split(",")): it still flows on, but isn't the
     * parameter itself. {@code part} marks a piece of it split off on something other than a list separator
     * (type.split("_")[1]): the value as a whole isn't what the piece is.
     */
    private record Derived(Object of, boolean part) { }
    /** What a list is split on: the pieces of valid.split(",") are each a whole value. */
    private static final Set<String> LIST_SEPARATORS = Set.of(",", ", ", " & ", "&", ",\\s*", "\\s*,\\s*", " *, *");
    /** One of several tracked values, where branches join: valid, or valid.replace(...). */
    private record Either(Set<Object> alts) { }
    /**
     * The part of the method's String parameter from {@code offset} on, cut at instruction {@code site}:
     * property.substring(6) after the test for "inZone".
     */
    private record Cut(int offset, Object of, int site) { }
    /** An int constant: the 7 in property.substring(7). */
    private record IntConst(int value) { }
    /** A trait's param map, and whose params it holds. */
    private record MapRef(Context context) { }

    /** Engine methods whose first String argument is a param name (or, for SVAR, an SVar name). */
    private static final Map<String, Kind> ACCESSORS = Map.ofEntries(
        Map.entry("getParam", Kind.READ), Map.entry("hasParam", Kind.READ),
        Map.entry("getParamOrDefault", Kind.READ), Map.entry("getOriginalParam", Kind.READ),
        Map.entry("getAdditionalAbility", Kind.READ), Map.entry("getAdditionalAbilityList", Kind.READ),
        Map.entry("hasAdditionalAbility", Kind.READ),
        Map.entry("matchesValidParam", Kind.VALID),
        Map.entry("putParam", Kind.WRITE), Map.entry("removeParam", Kind.WRITE),
        Map.entry("getSVar", Kind.SVAR), Map.entry("hasSVar", Kind.SVAR), Map.entry("getSVarInt", Kind.SVAR));
    /** Lookups on a param map itself, e.g. {@code sa.getMapParams().get("X")}. */
    private static final Set<String> MAP_READS = Set.of("get", "containsKey", "getOrDefault");
    private static final Set<String> MAP_WRITES = Set.of("put", "remove");
    /** Calls that can return the ability they are made on, e.g. a root ability or the one that targets. */
    private static final Set<String> SAME_ABILITY = Set.of("getRootAbility", "getSATargetingCard");
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]*");
    /** A param inside an ability the engine writes itself, e.g. {@code "DB$ Pump | CumulativeUpkeep$ True"}. */
    private static final Pattern SCRIPT_KEY = Pattern.compile("(?:^|\\|)\\s*([A-Za-z][A-Za-z0-9]*)\\$");

    /**
     * A call and what it receives, the receiver first: a constant (String), the caller's n-th String parameter
     * (Integer), another tracked value, or null. {@code own} says, for each, whether it is one of the caller's
     * parameters (or a SAME_ABILITY call on one); {@code paramMap} whose param map the call is made on, if any.
     */
    private record Call(String target, List<Object> args, List<Boolean> own, Context paramMap, boolean apiChecked, int at) { }
    private record Method(String owner, String key, List<Call> calls) { }
    private record Accessor(Kind kind, int keyArg, Context context) { }

    private final List<Method> methods = new ArrayList<>();
    private final Map<String, String> superclasses = new HashMap<>();
    private final List<Read> scriptWrites = new ArrayList<>();
    /** Accessors found by forwarding, by "owner.name(desc)". */
    private final Map<String, Set<Accessor>> derived = new HashMap<>();

    /** Adds one class file. */
    void add(InputStream classFile) throws IOException {
        ClassNode cls = new ClassNode();
        new ClassReader(classFile).accept(cls, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        String self = cls.name;
        if (cls.superName != null) {
            superclasses.put(self, cls.superName);
        }
        List<String> strings = new ArrayList<>();
        for (FieldNode f : cls.fields) {
            if (f.value instanceof String s) {
                strings.add(s);
            }
        }
        for (MethodNode m : cls.methods) {
            for (AbstractInsnNode insn : m.instructions) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s) {
                    strings.add(s);
                } else if (insn instanceof InvokeDynamicInsnNode indy) {
                    // "DB$ Pump | " + key + "$ True" keeps its constant parts in the concatenation recipe
                    for (Object a : indy.bsmArgs) {
                        if (a instanceof String s) {
                            strings.add(s);
                        }
                    }
                }
            }
        }
        for (String s : strings) {
            Matcher m = SCRIPT_KEY.matcher(s);
            while (m.find()) {
                scriptWrites.add(new Read(self, null, Kind.WRITE, Context.ANY, m.group(1), true, false));
            }
        }
        for (MethodNode m : cls.methods) {
            if (m.instructions.size() == 0) {
                continue;
            }
            boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
            String key = self + "." + m.name + m.desc;
            Tracker tracker = new Tracker(self, key, m, slots(m.desc, isStatic, "Ljava/lang/String;"),
                buildsTraits(self) ? paramMapSlots(m.desc, m.signature, isStatic) : List.of());
            Frame<V>[] frames;
            try {
                frames = new Analyzer<>(tracker).analyze(self, m);
            } catch (AnalyzerException e) {
                throw new IOException("can't analyse " + key, e);
            }
            methods.add(new Method(self, key, calls(m, frames)));
        }
    }

    /**
     * Code that builds or runs card traits, where a Map parameter can hold a trait's params. Elsewhere a
     * Map<String, String> is the object's own, e.g. the params a Sticker is parsed from.
     */
    private static boolean buildsTraits(String owner) {
        return Stream.of("forge/game/ability/", "forge/game/spellability/", "forge/game/trigger/",
                "forge/game/staticability/", "forge/game/replacement/", "forge/game/CardTraitBase",
                "forge/game/TriggerReplacementBase", "forge/game/StaticEffect")
            .anyMatch(owner::startsWith);
    }

    /**
     * Map parameters that can hold a trait's params: a Map<String, String>. Other maps, such as the AI's
     * Map<String, Object> of options, don't hold script params.
     */
    private static List<Integer> paramMapSlots(String desc, String signature, boolean isStatic) {
        List<Integer> maps = slots(desc, isStatic, "Ljava/util/Map;");
        if (signature == null || maps.isEmpty()) {
            return maps;
        }
        List<String> erased = paramTypes(desc);
        List<String> generic = genericParamTypes(signature);
        if (generic.size() != erased.size()) {
            return maps; // e.g. an inner class constructor, whose signature leaves out the outer instance
        }
        List<Integer> out = new ArrayList<>();
        int slot = isStatic ? 0 : 1;
        for (int i = 0; i < erased.size(); i++) {
            if (generic.get(i).equals("Ljava/util/Map<Ljava/lang/String;Ljava/lang/String;>;")) {
                out.add(slot);
            }
            slot += erased.get(i).equals("J") || erased.get(i).equals("D") ? 2 : 1;
        }
        return out;
    }

    /** The parameter types of a generic method signature (JVMS 4.7.9.1), with their type arguments. */
    private static List<String> genericParamTypes(String signature) {
        List<String> out = new ArrayList<>();
        int i = signature.indexOf('(') + 1;
        while (signature.charAt(i) != ')') {
            int start = i;
            while (signature.charAt(i) == '[') {
                i++;
            }
            char c = signature.charAt(i);
            if (c == 'L') {
                for (int depth = 0; signature.charAt(i) != ';' || depth > 0; i++) {
                    depth += signature.charAt(i) == '<' ? 1 : signature.charAt(i) == '>' ? -1 : 0;
                }
            } else if (c == 'T') {
                i = signature.indexOf(';', i);
            }
            out.add(signature.substring(start, ++i));
        }
        return out;
    }

    /** Param reads that return the param's value as a String. */
    private static final Set<String> PARAM_VALUE_READS = Set.of("getParam", "getParamOrDefault", "getOriginalParam");

    /** Engine methods that match an object against a restriction such as {@code Creature.YouCtrl+nonToken}. */
    private static final Set<String> RESTRICTION_SINKS = Set.of("isValid", "getValidCards", "getValidCardCount",
        "matchesValid", "getValidCardsAsList", "restriction");

    private static boolean isTracked(Object a) {
        return a instanceof ParamValue || a instanceof Integer || a instanceof FieldValue || a instanceof ReturnValue
            || a instanceof Derived || a instanceof Either || a instanceof Cut;
    }

    /** A value made from {@code w}; made again from it, it is still that (so a loop's s = s.substring(1) settles). */
    private static Object derived(Object w) {
        return derived(w, false);
    }

    private static Object derived(Object w, boolean part) {
        if (w instanceof Either e) {
            Object out = null;
            for (Object alt : e.alts()) {
                out = out == null ? derived(alt, part) : either(out, derived(alt, part));
            }
            return out;
        }
        return w instanceof Derived d ? (part && !d.part() ? new Derived(d.of(), true) : d) : new Derived(w, part);
    }

    /** Whether a value is only a piece of what it was made from, on every path. */
    private static boolean isPart(Object v) {
        return v instanceof Derived d ? d.part() || isPart(d.of())
            : v instanceof Either e ? e.alts().stream().allMatch(ParamReadScanner::isPart)
            : v instanceof ReturnValue r && r.passed() != null && isPart(r.passed());
    }

    /**
     * The sources a value is made from, with no nesting: a returned value keeps its method but not what was passed to
     * it, which joins the alternatives. So a loop's s = fastReplace(s, ...) settles instead of growing.
     */
    private static Object roots(Object w) {
        if (w instanceof Derived d) {
            return roots(d.of());
        } else if (w instanceof Either e) {
            Object out = null;
            for (Object alt : e.alts()) {
                out = out == null ? roots(alt) : either(out, roots(alt));
            }
            return out;
        } else if (w instanceof ReturnValue r && r.passed() != null) {
            return either(new ReturnValue(r.method(), null), roots(r.passed()));
        }
        return w;
    }

    /** {@code a} or {@code b}, flattened. */
    private static Object either(Object a, Object b) {
        Set<Object> alts = new HashSet<>();
        for (Object w : List.of(a, b)) {
            if (w instanceof Either e) {
                alts.addAll(e.alts());
            } else {
                alts.add(w);
            }
        }
        return alts.size() == 1 ? alts.iterator().next() : new Either(Set.copyOf(alts));
    }

    /** A pending value as seen from anywhere: a method's own String parameter becomes that method's ParamOf. */
    private static Object located(Object a, Method m) {
        return a instanceof Integer i ? new ParamOf(m.key(), i)
            : a instanceof Derived d ? new Derived(located(d.of(), m), d.part())
            : a instanceof Cut c ? new Cut(c.offset(), located(c.of(), m), c.site())
            : a instanceof Either e ? new Either(e.alts().stream().map(x -> located(x, m)).collect(Collectors.toSet()))
            : a instanceof ReturnValue r && r.passed() != null ? new ReturnValue(r.method(), located(r.passed(), m)) : a;
    }

    /** The method a call runs, found in the class that declares it: this.getIsPresent2() names the subclass. */
    private String declared(String target) {
        if (methodKeys == null) {
            methodKeys = new HashSet<>();
            methods.forEach(m -> methodKeys.add(m.key()));
        }
        int paren = target.indexOf('(');
        int dot = target.lastIndexOf('.', paren);
        String member = target.substring(dot);
        for (String cls = target.substring(0, dot); cls != null; cls = superclasses.get(cls)) {
            if (methodKeys.contains(cls + member)) {
                return cls + member;
            }
        }
        return target;
    }

    private Set<String> methodKeys;

    /** The field a read names, in the class that stores it: a subclass's getfield names the subclass. */
    private String declaredField(String field, Map<String, List<Object>> into) {
        int dot = field.lastIndexOf('.');
        for (String cls = field.substring(0, dot); cls != null; cls = superclasses.get(cls)) {
            if (into.containsKey(cls + field.substring(dot))) {
                return cls + field.substring(dot);
            }
        }
        return field;
    }

    /** Where values land: what is stored in each field, and what each method returns. */
    private Map<String, List<Object>> flowsInto() {
        Map<String, List<Object>> into = new HashMap<>();
        for (Method m : methods) {
            for (Call c : m.calls()) {
                String to = c.target().startsWith(STORE) ? c.target().substring(STORE.length(), c.target().length() - PSEUDO_END.length())
                    : c.target().equals(RETURN) ? m.key() : null;
                if (to != null) {
                    c.args().stream().filter(ParamReadScanner::isTracked).findFirst()
                        .ifPresent(a -> into.computeIfAbsent(to, k -> new ArrayList<>()).add(located(a, m)));
                }
            }
        }
        return into;
    }

    /** The param reads and method parameters a value comes from, through fields and returns. */
    private Set<Object> sources(Object v, Map<String, List<Object>> into, Set<Object> seen) {
        Set<Object> out = new HashSet<>();
        if (!seen.add(v)) {
            return out;
        }
        if (v instanceof ParamValue || v instanceof ParamOf) {
            out.add(v);
        } else if (v instanceof Derived d) {
            out.addAll(sources(d.of(), into, seen));
        } else if (v instanceof Cut c) {
            out.addAll(sources(c.of(), into, seen));
        } else if (v instanceof Either e) {
            e.alts().forEach(x -> out.addAll(sources(x, into, seen)));
        } else if (v instanceof FieldValue f) {
            into.getOrDefault(declaredField(f.field(), into), List.of()).forEach(x -> out.addAll(sources(x, into, seen)));
        } else if (v instanceof ReturnValue r) {
            String method = declared(r.method());
            // a method outside the scanned classes (TextUtil.fastReplace) is taken to return a form of its argument
            if (!methodKeys.contains(method) && r.passed() != null) {
                out.addAll(sources(r.passed(), into, seen));
            }
            for (Object x : into.getOrDefault(method, List.of())) {
                for (Object src : sources(x, into, new HashSet<>(seen))) {
                    if (!(src instanceof ParamOf p && p.method().equals(method))) {
                        out.add(src);
                    } else if (r.passed() != null) {
                        out.addAll(sources(r.passed(), into, new HashSet<>(seen)));
                    }
                }
            }
        }
        return out;
    }

    /**
     * The param reads whose value reaches one of these engine methods: directly, through locals, fields, setters
     * and getters, or through a method that passes one of its String parameters on (found to a fixpoint).
     */
    private Set<ParamValue> reaching(Set<String> sinkNames) {
        return reaching(sinkNames, true);
    }

    private Set<ParamValue> reaching(Set<String> sinkNames, boolean skipCosts) {
        Map<String, List<Object>> into = flowsInto();
        // helper methods, and which of their String parameters reach a sink
        Map<String, Set<Integer>> sinks = new HashMap<>();
        Set<ParamValue> out = new HashSet<>();
        for (boolean changed = true; changed; ) {
            changed = false;
            for (Method m : methods) {
                for (Call c : m.calls()) {
                    String target = c.target().startsWith(LAMBDA) ? c.target().substring(LAMBDA.length()) : c.target();
                    if (!target.startsWith("forge/")) {
                        continue;
                    }
                    boolean named = sinkNames.contains(simpleName(target));
                    Set<Integer> positions = named ? null : sinks.get(declared(target));
                    if (!named && positions == null) {
                        continue;
                    }
                    for (Object a : taken(c, positions)) {
                        // a piece split off the value (EachType_Creature.YouCtrl) doesn't make the whole value one
                        if (isPart(a)) {
                            continue;
                        }
                        for (Object src : sources(located(a, m), into, new HashSet<>())) {
                            if (src instanceof ParamValue v) {
                                changed |= out.add(v);
                            } else if (src instanceof ParamOf p && !RESOLVERS.contains(simpleName(p.method()))
                                    && !(skipCosts && p.method().startsWith(COSTS))) {
                                changed |= sinks.computeIfAbsent(p.method(), k -> new HashSet<>()).add(p.index());
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * The tracked values a call passes to a sink: all of them for a named sink (null positions), else those in the
     * helper's String parameters that reach one.
     */
    private static List<Object> taken(Call c, Set<Integer> positions) {
        if (positions == null) {
            return c.args().stream().filter(ParamReadScanner::isTracked).collect(Collectors.toList());
        }
        List<Object> strings = stringArgs(c), out = new ArrayList<>();
        for (int i : positions) {
            if (i < strings.size() && isTracked(strings.get(i))) {
                out.add(strings.get(i));
            }
        }
        return out;
    }

    /** Costs (ChooseCard<1/Creature.YouCtrl>) hold restrictions inside a cost string: the value isn't one itself. */
    private static final String COSTS = "forge/game/cost/";
    /**
     * Defined-object and amount resolvers pass part of their String on to a restriction matcher (Valid... forms), but
     * the value they take is a defined object or an amount, not a restriction: they never become restriction sinks.
     */
    private static final Set<String> RESOLVERS = Set.of("getDefinedCards", "getDefinedPlayers", "getDefinedObjects",
        "getDefinedEntities", "getDefinedSpellAbilities", "calculateAmount", "xCount", "handlePaid");

    /** Engine methods that resolve a defined object (Self, TriggeredCard, Remembered ...) from a String. */
    private static final Set<String> DEFINED_SINKS = Set.of("getDefinedCards", "getDefinedPlayers", "getDefinedObjects",
        "getDefinedEntities", "getDefinedSpellAbilities", "filterListByType");

    /** The kind of object each defined-object resolver returns. */
    private static final Map<String, List<String>> DEFINED_KINDS = Map.of("getDefinedCards", List.of("card"),
        "filterListByType", List.of("card"), "getDefinedPlayers", List.of("player"), "getDefinedObjects", List.of("card", "player"),
        "getDefinedEntities", List.of("card", "player"), "getDefinedSpellAbilities", List.of("spell"));

    /**
     * The kinds of object (card, player, spell) each param's value is resolved to as a defined object. A cost (whose
     * value reaches the cost parser: UnlessCost$ Draw<1/Player.Activator>) holds its defined objects inside a cost.
     */
    Map<String, Set<String>> definedKinds() {
        Set<String> costs = new HashSet<>();
        reaching(Set.of("parseCostPart"), false).forEach(v -> costs.add(v.name()));
        Map<String, Set<String>> out = new TreeMap<>();
        DEFINED_KINDS.forEach((sink, kinds) -> reaching(Set.of(sink)).stream().filter(v -> !costs.contains(v.name()))
            .forEach(v -> out.computeIfAbsent(v.name(), k -> new TreeSet<>()).addAll(kinds)));
        return out;
    }

    /** A read for each param whose value reaches a defined-object resolver, made where the param is read. */
    List<Read> definedReads() {
        Set<String> kinds = definedKinds().keySet();
        List<Read> out = new ArrayList<>();
        for (ParamValue v : reaching(DEFINED_KINDS.keySet())) {
            if (kinds.contains(v.name())) {
                out.add(new Read(v.cls(), v.method(), Kind.RESTRICTION, v.context(), v.name(), v.own(), false));
            }
        }
        return out;
    }

    /** A read for each param whose value reaches a restriction matcher, made where the param is read. */
    List<Read> restrictionReads() {
        List<Read> out = new ArrayList<>();
        for (ParamValue v : reaching(RESTRICTION_SINKS)) {
            out.add(new Read(v.cls(), v.method(), Kind.RESTRICTION, v.context(), v.name(), v.own(), false));
        }
        return out;
    }

    /**
     * Prefixes the engine reads a comparison after, such as {@code cmcLE3}: after the {@code startsWith(prefix)} test
     * on a String parameter, it reads {@code substring(prefix.length() + 2)}, past a two-letter comparator.
     */
    Set<String> comparisonPrefixes(Set<String> inMethods) {
        Set<String> out = new TreeSet<>();
        for (Method m : methods) {
            if (!inMethods.contains(m.key())) {
                continue;
            }
            String prefix = null;
            for (Call c : m.calls()) {
                List<Object> a = c.args();
                if (c.target().startsWith("java/lang/String.startsWith") && a.get(0) instanceof Integer && a.get(1) instanceof String s) {
                    prefix = s;
                } else if (prefix != null && c.target().startsWith("java/lang/String.substring")
                        && a.get(1) instanceof IntConst i && i.value() == prefix.length() + 2) {
                    out.add(prefix);
                } else if (isComparison(c.target())) {
                    prefix = null;                                          // a later branch: property.equals("x")
                }
            }
        }
        return out;
    }

    /**
     * The methods a restriction property is matched in, by object kind: from each {@code hasProperty(String ...)},
     * every engine method it passes the property String on to, to a fixpoint.
     */
    Map<String, Set<String>> propertyMethods() {
        Map<String, Set<String>> byKind = new TreeMap<>();
        for (Method m : methods) {
            String kind = kindOf(m.owner());
            if (kind != null && simpleName(m.key()).equals("hasProperty") && m.key().contains("(Ljava/lang/String;")) {
                byKind.computeIfAbsent(kind, k -> new HashSet<>()).add(m.key());
            }
        }
        Map<String, Method> byKey = new HashMap<>();
        methods.forEach(m -> byKey.putIfAbsent(m.key(), m));
        for (Set<String> found : byKind.values()) {
            Deque<String> work = new ArrayDeque<>(found);
            while (!work.isEmpty()) {
                Method m = byKey.get(work.poll());
                if (m == null) {
                    continue;
                }
                for (Call c : m.calls()) {
                    if (c.target().startsWith("forge/game/") && c.args().stream().anyMatch(Integer.class::isInstance)
                            && byKey.containsKey(c.target()) && found.add(c.target())) {
                        work.add(c.target());
                    }
                }
            }
        }
        return byKind;
    }

    /**
     * The methods that resolve a defined object from a String, whose compared words name defined objects: the
     * resolvers, and every engine method they pass the String, or a part of it, on to (getPaidCards: Exiled).
     */
    Set<String> definedMethods() {
        Map<String, Method> byKey = new HashMap<>();
        methods.forEach(m -> byKey.putIfAbsent(m.key(), m));
        Set<String> out = new HashSet<>();
        Deque<String> work = new ArrayDeque<>();
        for (Method m : methods) {
            if (m.owner().startsWith("forge/game/") && DEFINED_SINKS.contains(simpleName(m.key()))) {
                out.add(m.key());
                work.add(m.key());
            }
        }
        while (!work.isEmpty()) {
            Method m = byKey.get(work.poll());
            if (m == null) {
                continue;
            }
            for (Call c : m.calls()) {
                String target = declared(c.target());
                if (target.startsWith("forge/game/") && byKey.containsKey(target) && !RESTRICTION_SINKS.contains(simpleName(target))
                        && c.args().stream().anyMatch(ParamReadScanner::fromParameter) && out.add(target)) {
                    work.add(target);
                }
            }
        }
        return out;
    }

    /**
     * The names of the lists a cost records what it paid with (Exiled, Sacrificed), which a defined object can name:
     * what a cost's getHashFor...List returns, or what is passed to addCostToHashList.
     */
    Set<String> paidListKeys() {
        Set<String> out = new TreeSet<>();
        for (Method m : methods) {
            boolean hash = simpleName(m.key()).startsWith("getHashFor") && m.key().endsWith(")Ljava/lang/String;");
            for (Call c : m.calls()) {
                if (hash && c.target().equals(RETURN) && c.args().get(0) instanceof String s) {
                    out.add(s);
                } else if (simpleName(c.target()).equals("addCostToHashList")) {
                    stringArgs(c).stream().filter(String.class::isInstance).forEach(s -> out.add((String) s));
                }
            }
        }
        return out;
    }

    /**
     * Placeholders the engine substitutes in ability text before it resolves it, such as ShieldEffectTarget in
     * fastReplace(subAbString, "ShieldEffectTarget", ...): a script can name them as a defined object.
     */
    Set<String> placeholders() {
        Set<String> out = new TreeSet<>();
        for (Method m : methods) {
            for (Call c : m.calls()) {
                if (c.target().startsWith("forge/util/TextUtil.fastReplace(") && c.args().size() == 3
                        && c.args().get(1) instanceof String s && NAME.matcher(s).matches()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    /** The method's own String parameter, or a part or form of it. */
    private static boolean fromParameter(Object v) {
        return v instanceof Integer || v instanceof Cut || v instanceof Derived d && fromParameter(d.of())
            || v instanceof ReturnValue r && r.passed() != null && fromParameter(r.passed())
            || v instanceof Either e && e.alts().stream().anyMatch(ParamReadScanner::fromParameter);
    }

    /**
     * The method names and classes the restriction scan is keyed on that no scanned method has any more: a rename
     * would silently stop the params reached through it being checked.
     */
    Set<String> staleNames() {
        Set<String> names = new HashSet<>();
        methods.forEach(m -> names.add(simpleName(m.key())));
        Set<String> out = new TreeSet<>();
        Stream.of(RESTRICTION_SINKS, RESOLVERS, DEFINED_SINKS, PARAM_VALUE_READS, ARGUMENT_PARSERS.keySet(), DEFINED_KINDS.keySet())
            .flatMap(Set::stream)
            .filter(n -> !names.contains(n)).forEach(out::add);
        if (comparators().isEmpty()) {
            out.add("Expressions.compare");
        }
        for (String kind : List.of("card", "player", "spell")) {
            if (!propertyMethods().containsKey(kind)) {
                out.add("hasProperty of " + kind);
            }
            if (!headMethods().containsKey(kind)) {
                out.add("isValid of " + kind);
            }
        }
        return out;
    }

    /** Engine methods that parse a property's argument, by name, and what kind of argument that makes it. */
    private static final Map<String, String> ARGUMENT_PARSERS = Map.of("smartValueOf", "zone", "listValueOf", "zone",
        "hasStartOfUnHiddenKeyword", "keyword", "sharesNameWith", "name", "calculateAmount", "amount");

    /**
     * What each property prefix's argument is, and the words the engine compares it with. The engine cuts the
     * argument out right after testing for the prefix, with {@code property.substring(prefix.length())}, or {@code + 2}
     * past a comparator, and passes the cut to a parser ({@code inZone}: ZoneType.smartValueOf, a zone) or compares it
     * ({@code rhs.equals("Chosen")}). A cut is followed by where it was made, so prefixes sharing a variable or a
     * length don't mix.
     */
    record Arguments(Map<String, String> kinds, Map<String, Set<String>> words) { }

    Arguments arguments(Set<String> inMethods) {
        Map<String, String> kinds = new TreeMap<>();
        Map<String, Set<String>> words = new TreeMap<>();
        Set<String> conflicting = new HashSet<>(), comparing = comparisonPrefixes(inMethods);
        for (Method m : methods) {
            if (!inMethods.contains(m.key())) {
                continue;
            }
            Map<Integer, String> prefixAt = new HashMap<>();
            List<String> seen = new ArrayList<>();
            for (Call c : m.calls()) {
                List<Object> a = c.args();
                if (c.target().startsWith("java/lang/String.startsWith") && a.get(0) instanceof Integer && a.get(1) instanceof String s) {
                    seen.add(s);
                } else if (c.target().startsWith("java/lang/String.substring") && a.get(0) instanceof Integer
                        && a.get(1) instanceof IntConst at) {
                    // the nearest test the cut fits: with's argument is cut after a test for !startsWith("without")
                    for (int i = seen.size() - 1; i >= 0; i--) {
                        String p = seen.get(i);
                        if (at.value() == p.length() || comparing.contains(p) && at.value() == p.length() + 2) {
                            prefixAt.put(c.at(), p);
                            break;
                        }
                    }
                } else if (isComparison(c.target())) {
                    String word = a.get(1) instanceof String s ? s : a.get(0) instanceof String s ? s : null;
                    for (Cut cut : cuts(a.get(0) instanceof String ? a.get(1) : a.get(0), Set.of())) {
                        String p = prefixAt.get(cut.site());
                        if (p != null && word != null) {
                            words.computeIfAbsent(p, k -> new TreeSet<>()).add(word);
                        }
                    }
                } else {
                    String kind = c.target().startsWith("forge/game/") ? ARGUMENT_PARSERS.get(simpleName(c.target())) : null;
                    if (kind == null) {
                        continue;
                    }
                    for (Object v : stringArgs(c)) {
                        for (Cut cut : cuts(v, unscanned())) {
                            String p = prefixAt.get(cut.site());
                            if (p == null) {
                                continue;
                            }
                            if (kinds.containsKey(p) && !kinds.get(p).equals(kind)) {
                                conflicting.add(p);
                            }
                            kinds.put(p, kind);
                        }
                    }
                }
            }
        }
        kinds.keySet().removeAll(conflicting);
        return new Arguments(kinds, words);
    }

    /**
     * The cuts a value is, passed on as cut: a cut the engine transforms further (wasCastFrom strips "Your" from it)
     * isn't the whole argument, so it doesn't count. A text helper outside the scan ({@code passThrough}), such as
     * TextUtil.fastReplace(name, ";", ","), keeps it whole.
     */
    private static List<Cut> cuts(Object v, Set<String> passThrough) {
        if (v instanceof Cut c) {
            return List.of(c);
        } else if (v instanceof ReturnValue r && r.passed() != null && passThrough.contains(r.method())) {
            return cuts(r.passed(), passThrough);
        } else if (v instanceof Either e) {
            List<Cut> out = new ArrayList<>();
            for (Object alt : e.alts()) {
                if (alt instanceof ReturnValue r && r.passed() == null && passThrough.contains(r.method())) {
                    continue;                                               // the helper itself, flattened out
                }
                List<Cut> c = cuts(alt, passThrough);
                if (c.isEmpty()) {
                    return List.of();
                }
                out.addAll(c);
            }
            return out;
        }
        return List.of();
    }

    /** forge/util text helpers called from the engine, which the scan doesn't read. */
    private Set<String> unscanned() {
        Set<String> out = new HashSet<>();
        for (Method m : methods) {
            for (Call c : m.calls()) {
                if (c.target().startsWith("forge/util/TextUtil.") && !methodKeys().contains(c.target())) {
                    out.add(c.target());
                }
            }
        }
        return out;
    }

    private Set<String> methodKeys() {
        declared("x.y()V");
        return methodKeys;
    }

    /** The two-letter comparators Expressions.compare tests a comparison for: EQ, LE, M2 ... */
    Set<String> comparators() {
        Set<String> compare = new HashSet<>();
        methods.stream().filter(m -> m.key().startsWith("forge/util/Expressions.compare(")).forEach(m -> compare.add(m.key()));
        Set<String> out = new TreeSet<>();
        comparedStrings(compare, false).values().forEach(words -> words.stream().filter(w -> w.matches("[A-Z][A-Z0-9]")).forEach(out::add));
        return out;
    }

    /** The {@code isValid(String ...)} methods, which read a restriction's head, by object kind. */
    Map<String, Set<String>> headMethods() {
        Map<String, Set<String>> byKind = new TreeMap<>();
        for (Method m : methods) {
            String kind = kindOf(m.owner());
            if (kind != null && simpleName(m.key()).equals("isValid") && m.key().contains("isValid(Ljava/lang/String;")) {
                byKind.computeIfAbsent(kind, k -> new HashSet<>()).add(m.key());
            }
        }
        return byKind;
    }

    /** card, player or spell, for the classes restrictions are matched on. */
    private static String kindOf(String owner) {
        return owner.equals("forge/game/card/Card") || owner.equals("forge/game/card/CardState") ? "card"
            : owner.equals("forge/game/player/Player") ? "player"
            : owner.equals("forge/game/spellability/SpellAbility") ? "spell" : null;
    }

    /** Constants the engine compares a param's own value with ({@code validCard.equals("LessPowerThanBlocker")}), by param. */
    Map<String, Set<String>> comparedValues() {
        Map<String, List<Object>> into = flowsInto();
        Map<String, Set<String>> out = new TreeMap<>();
        for (Method m : methods) {
            for (Call c : m.calls()) {
                if (!isComparison(c.target())) {
                    continue;
                }
                // the receiver and the first argument: valid.equals("X") or "X".equals(valid)
                Object a = c.args().get(0), b = c.args().get(1);
                Object v = isTracked(a) && !(a instanceof Integer) ? a : isTracked(b) && !(b instanceof Integer) ? b : null;
                String s = a instanceof String x ? x : b instanceof String x ? x : null;
                if (v == null || s == null) {
                    continue;
                }
                // "True".equalsIgnoreCase(cannotCounterSpell) compares the AddsNoCounter value held in a field
                for (Object src : sources(v, into, new HashSet<>())) {
                    if (src instanceof ParamValue p) {
                        out.computeIfAbsent(p.name(), k -> new TreeSet<>()).add(s);
                    }
                }
            }
        }
        return out;
    }

    /**
     * The constants compared by {@code String.equals}, {@code equalsIgnoreCase}, {@code startsWith}, {@code contains}
     * or {@code endsWith}, by method, in the methods {@code which} accepts. With {@code onParameter}, only comparisons
     * on one of the method's String parameters count, so a chosen colour or a counter name doesn't.
     */
    Map<String, Set<String>> comparedStrings(Set<String> which, boolean onParameter) {
        Map<String, Set<String>> out = new TreeMap<>();
        for (Method m : methods) {
            if (!which.contains(m.key())) {
                continue;
            }
            for (Call c : m.calls()) {
                if (!isComparison(c.target())) {
                    continue;
                }
                // the receiver and the first argument: property.equals("X") or "X".equals(property)
                Object a = c.args().get(0), b = c.args().get(1);
                String s = b instanceof String x ? x : a instanceof String x ? x : null;
                if (onParameter && !(a instanceof Integer || b instanceof Integer)) {
                    s = null;
                }
                if (s != null) {
                    out.computeIfAbsent(simpleName(c.target()), k -> new TreeSet<>()).add(s);
                }
            }
        }
        return out;
    }

    private static boolean isComparison(String target) {
        return target.startsWith("java/lang/String.")
            && Set.of("equals", "equalsIgnoreCase", "startsWith", "contains", "endsWith").contains(simpleName(target));
    }

    /** Every name passed to an accessor, plus every param in an ability string the engine writes. */
    List<Read> result() {
        // sb.append(key).append("$ True | ...") builds an ability with a param named by the key parameter
        for (Method m : methods) {
            List<Call> calls = m.calls();
            for (int i = 0; i + 1 < calls.size(); i++) {
                if (lastAppended(calls.get(i)) instanceof Integer param
                        && lastAppended(calls.get(i + 1)) instanceof String s && s.startsWith("$")) {
                    derived.computeIfAbsent(m.key(), x -> new HashSet<>()).add(new Accessor(Kind.WRITE, param, Context.ANY));
                }
            }
        }
        // a method forwarding one of its String parameters into an accessor's key is an accessor
        for (boolean changed = true; changed; ) {
            changed = false;
            for (Method m : methods) {
                if (ACCESSORS.containsKey(simpleName(m.key()))) {
                    continue;
                }
                for (Call c : m.calls()) {
                    for (Accessor a : accessors(c)) {
                        if (key(c, a) instanceof Integer param) {
                            changed |= derived.computeIfAbsent(m.key(), x -> new HashSet<>())
                                .add(new Accessor(a.kind(), param, a.context()));
                        }
                    }
                }
            }
        }
        List<Read> out = new ArrayList<>(scriptWrites);
        for (Method m : methods) {
            for (Call c : m.calls()) {
                for (Accessor a : accessors(c)) {
                    if (key(c, a) instanceof String s && NAME.matcher(s).matches()) {
                        out.add(new Read(m.owner(), m.key(), a.kind(), a.context(), s, onParameter(c), c.apiChecked()));
                    }
                }
            }
        }
        return out;
    }

    /**
     * Which scanned methods each scanned method calls outside an API check (inside one with
     * {@code apiChecked}), inherited calls resolved to where they're declared.
     */
    Map<String, Set<String>> callGraph(boolean apiChecked) {
        Set<String> known = new HashSet<>();
        methods.forEach(m -> known.add(m.key()));
        Map<String, Set<String>> out = new HashMap<>();
        for (Method m : methods) {
            Set<String> callees = out.computeIfAbsent(m.key(), k -> new HashSet<>());
            for (Call c : m.calls()) {
                if (c.apiChecked() != apiChecked) {
                    continue;
                }
                String target = c.target();
                String owner = target.substring(0, target.lastIndexOf('.', target.indexOf('(')));
                String member = target.substring(owner.length());
                for (String cls = owner; cls != null; cls = superclasses.get(cls)) {
                    if (known.contains(cls + member)) {
                        callees.add(cls + member);
                        break;
                    }
                }
            }
        }
        return out;
    }

    private Set<Accessor> accessors(Call c) {
        String target = c.target();
        String owner = target.substring(0, target.lastIndexOf('.', target.indexOf('(')));
        String name = simpleName(target);
        Kind k = owner.startsWith("forge/") ? ACCESSORS.get(name) : null;
        if (k != null) {
            return Set.of(new Accessor(k, 0, contextOf(owner)));
        }
        if (c.paramMap() != null && owner.equals("java/util/Map")) {
            if (MAP_READS.contains(name)) {
                return Set.of(new Accessor(Kind.READ, 0, c.paramMap()));
            } else if (MAP_WRITES.contains(name)) {
                return Set.of(new Accessor(Kind.WRITE, 0, c.paramMap()));
            }
        }
        // an inherited method is called through the subclass: look it up where it's declared
        String member = target.substring(owner.length());
        for (String cls = owner; cls != null; cls = superclasses.get(cls)) {
            Set<Accessor> found = derived.get(cls + member);
            if (found != null) {
                return found;
            }
        }
        return Set.of();
    }

    private static Context contextOf(String owner) {
        if (owner.startsWith("forge/game/trigger/")) {
            return Context.TRIGGER;
        } else if (owner.startsWith("forge/game/staticability/") || owner.startsWith("forge/game/StaticEffect")) {
            // StaticEffect holds the params of the static ability it applies
            return Context.STATIC;
        } else if (owner.startsWith("forge/game/replacement/")) {
            return Context.REPLACEMENT;
        } else if (owner.startsWith("forge/game/spellability/")) {
            return Context.ABILITY;
        }
        return Context.ANY;
    }

    /** The key argument of a call: its keyArg-th String parameter (a Map's Object key). */
    private static Object key(Call c, Accessor a) {
        List<Object> strings = stringArgs(c);
        return a.keyArg() < strings.size() ? strings.get(a.keyArg()) : null;
    }

    /**
     * Whether a direct accessor call is made on one of the method's parameters (or a SAME_ABILITY call on one). A
     * helper passed the key, such as getDefinedCards(host, "Defined", sa), counts as one.
     */
    private static boolean onParameter(Call c) {
        if (!c.target().startsWith("forge/") || !ACCESSORS.containsKey(simpleName(c.target())) || !hasReceiver(c)) {
            return true;
        }
        return c.own().get(0);
    }

    /** What a StringBuilder.append(String) call appends, if the scan knows it; else null. */
    private static Object lastAppended(Call c) {
        return c.target().equals("java/lang/StringBuilder.append(Ljava/lang/String;)Ljava/lang/StringBuilder;") ? c.args().get(1) : null;
    }

    /** A value on the operand stack or in a local, as {@link Tracker} sees it. */
    private record V(int size, Object what, boolean own) implements Value {
        @Override
        public int getSize() {
            return size;
        }
    }

    /**
     * Tags the values the scan follows as ASM's Analyzer runs a method: String and int constants, the method's own
     * String parameters (by index), param reads, String fields, what String-returning calls return, and param maps.
     * Values that differ where branches join become unknown.
     */
    private static final class Tracker extends Interpreter<V> {
        private final String self, key;
        private final List<Integer> stringSlots, mapSlots;
        private final MethodNode method;

        Tracker(String self, String key, MethodNode method, List<Integer> stringSlots, List<Integer> mapSlots) {
            super(Opcodes.ASM9);
            this.self = self;
            this.key = key;
            this.stringSlots = stringSlots;
            this.mapSlots = mapSlots;
            this.method = method;
        }

        private static V unknown(int size) {
            return new V(size, null, false);
        }

        @Override
        public V newValue(Type type) {
            return type == Type.VOID_TYPE ? null : unknown(type == null ? 1 : type.getSize());
        }

        @Override
        public V newParameterValue(boolean isInstanceMethod, int local, Type type) {
            Object what = stringSlots.contains(local) ? (Object) stringSlots.indexOf(local)
                : mapSlots.contains(local) ? new MapRef(Context.ANY) : null;
            return new V(type.getSize(), what, true);
        }

        @Override
        public V newOperation(AbstractInsnNode insn) {
            int op = insn.getOpcode();
            if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) {
                return new V(1, new IntConst(op - Opcodes.ICONST_0), false);
            } else if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) {
                return new V(1, new IntConst(((IntInsnNode) insn).operand), false);
            } else if (op == Opcodes.LDC) {
                Object cst = ((LdcInsnNode) insn).cst;
                return cst instanceof String s ? new V(1, s, false)
                    : cst instanceof Integer i ? new V(1, new IntConst(i), false)
                    : unknown(cst instanceof Long || cst instanceof Double ? 2 : 1);
            } else if (op == Opcodes.GETSTATIC) {
                return unknown(Type.getType(((FieldInsnNode) insn).desc).getSize());
            }
            return unknown(op == Opcodes.LCONST_0 || op == Opcodes.LCONST_1 || op == Opcodes.DCONST_0 || op == Opcodes.DCONST_1 ? 2 : 1);
        }

        @Override
        public V copyOperation(AbstractInsnNode insn, V value) {
            // property = property.substring(9): the parameter, reassigned, is still the parameter
            if (insn.getOpcode() == Opcodes.ASTORE && stringSlots.contains(((VarInsnNode) insn).var)) {
                return new V(1, stringSlots.indexOf(((VarInsnNode) insn).var), true);
            }
            return value;
        }

        @Override
        public V unaryOperation(AbstractInsnNode insn, V value) {
            switch (insn.getOpcode()) {
                case Opcodes.CHECKCAST:
                    return value;
                case Opcodes.GETFIELD: {
                    FieldInsnNode f = (FieldInsnNode) insn;
                    if (f.name.toLowerCase(Locale.ROOT).endsWith("params")) {
                        return new V(1, new MapRef(contextOf(f.owner)), false);
                    }
                    // a String field is followed to what the engine stores in it
                    return f.desc.equals("Ljava/lang/String;") || f.desc.equals("[Ljava/lang/String;")
                        ? new V(1, new FieldValue(f.owner + "." + f.name), false) : unknown(Type.getType(f.desc).getSize());
                }
                case Opcodes.LNEG, Opcodes.DNEG, Opcodes.I2L, Opcodes.I2D, Opcodes.L2D, Opcodes.F2L, Opcodes.F2D, Opcodes.D2L:
                    return unknown(2);
                default:
                    return unknown(1);
            }
        }

        @Override
        public V binaryOperation(AbstractInsnNode insn, V value1, V value2) {
            switch (insn.getOpcode()) {
                case Opcodes.AALOAD:
                    // property.split("_")[1]: part of the value
                    return isTracked(value1.what()) ? new V(1, derived(value1.what()), false) : unknown(1);
                case Opcodes.LALOAD, Opcodes.DALOAD, Opcodes.LADD, Opcodes.DADD, Opcodes.LSUB, Opcodes.DSUB, Opcodes.LMUL,
                     Opcodes.DMUL, Opcodes.LDIV, Opcodes.DDIV, Opcodes.LREM, Opcodes.DREM, Opcodes.LSHL, Opcodes.LSHR,
                     Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR:
                    return unknown(2);
                default:
                    return unknown(1);
            }
        }

        @Override
        public V ternaryOperation(AbstractInsnNode insn, V value1, V value2, V value3) {
            return unknown(1);
        }

        @Override
        public V naryOperation(AbstractInsnNode insn, List<? extends V> values) {
            if (insn instanceof MethodInsnNode m) {
                return returned(m, values);
            }
            return insn instanceof InvokeDynamicInsnNode indy ? newValue(Type.getReturnType(indy.desc)) : unknown(1);
        }

        /** What a call returns, as far as the scan follows it. */
        private V returned(MethodInsnNode m, List<? extends V> values) {
            Type ret = Type.getReturnType(m.desc);
            if (ret == Type.VOID_TYPE) {
                return null;
            }
            boolean hasReceiver = m.getOpcode() != Opcodes.INVOKESTATIC;
            V receiver = hasReceiver ? values.get(0) : null;
            List<? extends V> params = values.subList(hasReceiver ? 1 : 0, values.size());
            String target = m.owner + "." + m.name + m.desc;
            Object first = null, passed = null;
            Type[] types = Type.getArgumentTypes(m.desc);
            for (int i = 0; i < types.length; i++) {
                Object w = params.get(i).what();
                if (first == null && (types[i].getDescriptor().equals("Ljava/lang/String;")
                        || m.owner.equals("java/util/Map") && types[i].getDescriptor().equals("Ljava/lang/Object;"))) {
                    first = w == null ? "" : w;
                }
                if (passed == null && isTracked(w)) {
                    passed = w;
                }
            }
            // the value a param read returns, followed to see whether it reaches a restriction matcher
            if (first instanceof String k && NAME.matcher(k).matches()) {
                if (m.owner.startsWith("forge/") && PARAM_VALUE_READS.contains(m.name)) {
                    return new V(1, new ParamValue(k, contextOf(m.owner), receiver != null && receiver.own(), self, key), false);
                }
                if (m.owner.equals("java/util/Map") && m.name.startsWith("get") && receiver.what() instanceof MapRef map) {
                    return new V(1, new ParamValue(k, map.context(), true, self, key), false);  // this.mapParams.get("X")
                }
            }
            // a trait's param map (a StaticAbility's holds static params), or a copy of one
            if (m.name.equals("getMapParams") || m.name.equals("getOriginalMapParams")) {
                return new V(1, new MapRef(contextOf(m.owner)), false);
            }
            if (ret.getDescriptor().endsWith("Map;")) {
                for (V v : values) {
                    if (v.what() instanceof MapRef) {
                        return new V(1, v.what(), false);
                    }
                }
            }
            if (SAME_ABILITY.contains(m.name) && receiver != null && receiver.own()) {
                return new V(1, null, true);
            }
            String r = ret.getDescriptor();
            if (r.equals("Ljava/lang/String;") || r.equals("[Ljava/lang/String;")) {
                if (m.owner.startsWith("forge/")) {
                    return new V(1, new ReturnValue(target, passed == null ? null : roots(passed)), false); // fastReplace(valid, ...)
                }
                if (passed != null) {
                    return new V(1, derived(passed), false);
                }
                if (m.name.equals("substring") && m.owner.equals("java/lang/String") && receiver.what() instanceof Integer
                        && params.get(0).what() instanceof IntConst at) {
                    return new V(1, new Cut(at.value(), receiver.what(), method.instructions.indexOf(m)), false);
                }
                if (m.owner.equals("java/lang/String") && receiver != null && isTracked(receiver.what())) {
                    // property.substring(18), type.split("_"): a piece, unless split into list items
                    boolean part = m.name.equals("substring") || m.name.equals("split")
                        && !(params.get(0).what() instanceof String sep && LIST_SEPARATORS.contains(sep));
                    return new V(1, derived(receiver.what(), part), false);
                }
            }
            // validTgts.clone(), Arrays.copyOf(validTgts, n): a copy of the value
            if (m.owner.startsWith("[") && receiver != null && isTracked(receiver.what())) {
                return new V(1, receiver.what(), false);
            }
            if (m.owner.equals("java/util/Arrays") && m.name.startsWith("copyOf") && passed != null) {
                return new V(1, passed, false);
            }
            return unknown(ret.getSize());
        }

        @Override
        public void returnOperation(AbstractInsnNode insn, V value, V expected) {
        }

        /**
         * Where branches join: tracked values from both sides combine, a tracked value beats an untracked one (the
         * value may be it), and anything else becomes unknown. Only a value that is a parameter on both sides is one.
         */
        @Override
        public V merge(V value1, V value2) {
            if (value1.equals(value2)) {
                return value1;
            }
            Object a = value1.what(), b = value2.what();
            Object what = isTracked(a) && isTracked(b) ? either(a, b)
                : isTracked(a) || a instanceof MapRef ? a
                : isTracked(b) || b instanceof MapRef ? b : null;
            return new V(Math.min(value1.size(), value2.size()), what, value1.own() && value2.own());
        }
    }

    /**
     * The calls a method makes, each with what it receives, from the frames ASM's Analyzer computed. A field store
     * and a return become pseudo-calls holding the value, and a lambda a call to the method it runs, holding the
     * Strings it captures (that method's first String parameters).
     */
    private static List<Call> calls(MethodNode m, Frame<V>[] frames) {
        boolean[] checked = apiChecked(m);
        List<Call> calls = new ArrayList<>();
        for (int i = 0; i < frames.length; i++) {
            Frame<V> f = frames[i];
            AbstractInsnNode insn = m.instructions.get(i);
            if (f == null) {
                continue;
            }
            if (insn instanceof MethodInsnNode mi) {
                int n = Type.getArgumentTypes(mi.desc).length + (mi.getOpcode() == Opcodes.INVOKESTATIC ? 0 : 1);
                List<V> vals = top(f, n);
                Context map = mi.getOpcode() != Opcodes.INVOKESTATIC && vals.get(0).what() instanceof MapRef r ? r.context() : null;
                calls.add(new Call(mi.owner + "." + mi.name + mi.desc, whats(vals), owns(vals), map, checked[i], i));
            } else if (insn instanceof InvokeDynamicInsnNode indy && indy.bsmArgs.length >= 2 && indy.bsmArgs[1] instanceof Handle h) {
                Type[] captured = Type.getArgumentTypes(indy.desc);
                List<V> vals = top(f, captured.length), strings = new ArrayList<>();
                for (int k = 0; k < captured.length; k++) {
                    if (captured[k].getDescriptor().equals("Ljava/lang/String;")) {
                        strings.add(vals.get(k));
                    }
                }
                calls.add(new Call(LAMBDA + h.getOwner() + "." + h.getName() + h.getDesc(), whats(strings), owns(strings), null, false, i));
            } else if (insn instanceof FieldInsnNode fi && (fi.getOpcode() == Opcodes.PUTFIELD || fi.getOpcode() == Opcodes.PUTSTATIC)) {
                List<V> vals = top(f, 1);
                calls.add(new Call(STORE + fi.owner + "." + fi.name + PSEUDO_END, whats(vals), owns(vals), null, false, i));
            } else if (insn.getOpcode() == Opcodes.ARETURN) {
                List<V> vals = top(f, 1);
                calls.add(new Call(RETURN, whats(vals), owns(vals), null, false, i));
            }
        }
        return calls;
    }

    private static List<V> top(Frame<V> f, int n) {
        List<V> out = new ArrayList<>();
        for (int i = f.getStackSize() - n; i < f.getStackSize(); i++) {
            out.add(f.getStack(i));
        }
        return out;
    }

    private static List<Object> whats(List<V> vals) {
        List<Object> out = new ArrayList<>();
        vals.forEach(v -> out.add(v.what()));
        return out;
    }

    private static List<Boolean> owns(List<V> vals) {
        List<Boolean> out = new ArrayList<>();
        vals.forEach(v -> out.add(v.own()));
        return out;
    }

    /** What a call passes in its String parameters (a Map's Object key counts), in order. */
    private static List<Object> stringArgs(Call c) {
        if (c.target().startsWith(LAMBDA)) {
            return c.args();
        }
        String target = c.target();
        boolean map = target.startsWith("java/util/Map.");
        Type[] types = Type.getArgumentTypes(target.substring(target.indexOf('(')));
        int offset = c.args().size() - types.length;
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < types.length; i++) {
            String d = types[i].getDescriptor();
            if (d.equals("Ljava/lang/String;") || map && d.equals("Ljava/lang/Object;")) {
                out.add(c.args().get(offset + i));
            }
        }
        return out;
    }

    /** Whether a call is made on an object, held first in its args. */
    private static boolean hasReceiver(Call c) {
        String target = c.target();
        return c.args().size() > Type.getArgumentTypes(target.substring(target.indexOf('('))).length;
    }

    /** Local-variable slots holding the method's parameters of this type (null: all, and this), in order. */
    private static List<Integer> slots(String desc, boolean isStatic, String wanted) {
        List<Integer> slots = new ArrayList<>();
        if (wanted == null && !isStatic) {
            slots.add(0);
        }
        int slot = isStatic ? 0 : 1;
        for (String type : paramTypes(desc)) {
            if (wanted == null || type.equals(wanted)) {
                slots.add(slot);
            }
            slot += type.equals("J") || type.equals("D") ? 2 : 1;
        }
        return slots;
    }

    private static List<String> paramTypes(String desc) {
        List<String> out = new ArrayList<>();
        for (int i = 1; desc.charAt(i) != ')'; i++) {
            int start = i;
            while (desc.charAt(i) == '[') {
                i++;
            }
            if (desc.charAt(i) == 'L') {
                i = desc.indexOf(';', i);
            }
            out.add(desc.substring(start, i + 1));
        }
        return out;
    }

    /**
     * The instructions after an ability's API is checked: from {@code api == ApiType.X} or
     * {@code ApiType.X.equals(api)} to where the test jumps when it fails, and the body of a {@code switch}
     * on an ApiType. Approximate, as a condition joined to the check by || lands in the range too.
     */
    private static boolean[] apiChecked(MethodNode m) {
        boolean[] out = new boolean[m.instructions.size()];
        AbstractInsnNode prev = null;
        int switchMap = -100;
        for (int i = 0; i < out.length; i++) {
            AbstractInsnNode insn = m.instructions.get(i);
            if (insn.getOpcode() < 0) {
                continue;
            }
            int op = insn.getOpcode();
            boolean compare = prev instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.owner.equals("forge/game/ability/ApiType");
            boolean equals = prev instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL
                && mi.owner.equals("forge/game/ability/ApiType") && mi.name.equals("equals");
            if (op == Opcodes.IF_ACMPNE && compare || op == Opcodes.IFEQ && equals) {
                mark(out, i + 1, m.instructions.indexOf(((JumpInsnNode) insn).label));
            } else if (insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode) {
                if (i - switchMap <= 8) {                                   // $SwitchMap[api.ordinal()]
                    List<LabelNode> labels = new ArrayList<>(insn instanceof TableSwitchInsnNode ts ? ts.labels : ((LookupSwitchInsnNode) insn).labels);
                    labels.add(insn instanceof TableSwitchInsnNode ts ? ts.dflt : ((LookupSwitchInsnNode) insn).dflt);
                    int end = i;
                    for (LabelNode l : labels) {
                        end = Math.max(end, m.instructions.indexOf(l));
                    }
                    mark(out, i, end);
                }
            }
            if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.name.endsWith("$forge$game$ability$ApiType")) {
                switchMap = i;
            }
            prev = insn;
        }
        return out;
    }

    private static void mark(boolean[] out, int from, int to) {
        for (int i = Math.max(0, from); i < Math.min(to, out.length); i++) {
            out[i] = true;
        }
    }

    /** "owner.name(desc)" -> "name" */
    private static String simpleName(String target) {
        int paren = target.indexOf('(');
        return target.substring(target.lastIndexOf('.', paren) + 1, paren);
    }
}
