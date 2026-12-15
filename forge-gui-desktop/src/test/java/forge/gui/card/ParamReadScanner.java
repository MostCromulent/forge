package forge.gui.card;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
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
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

/**
 * Finds the card-script params the engine reads by looking at its bytecode, without loading any class.
 * {@code sa.getParam("NumCards")} compiles to {@code ldc "NumCards"} followed by the call, so the
 * constant in the key position of a param accessor call is a param. The call also names the receiver's
 * type, which says whose param it is: {@code t.getParam("Destination")} on a Trigger reads a trigger
 * param even inside AbilityUtils. Methods that pass one of their own String arguments on to the key
 * position, such as {@code getDefinedPlayersOrTargeted(sa, "TokenOwner")}, become accessors too.
 *
 * A data-flow analysis of each method gives the instructions that can produce each argument of a call,
 * followed back through locals, casts and dups, so a key chosen by a conditional yields each of its
 * constants. Keys held in non-constant fields or built at runtime are missed.
 */
final class ParamReadScanner {

    enum Kind { READ, VALID, WRITE, SVAR }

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
     * A call: for each of its String arguments (a Map's Object key), what it can be, a constant (String) or
     * the caller's n-th String parameter (Integer); whether it's made on one of the caller's parameters,
     * and whose param map it's made on, if it's made on one.
     */
    private record Call(String target, List<Set<Object>> args, boolean own, Context paramMap,
                        boolean apiChecked) { }
    private record Method(String owner, String key, List<Call> calls) { }
    private record Accessor(Kind kind, int keyArg, Context context) { }

    private final List<Method> methods = new ArrayList<>();
    private final Map<String, String> superclasses = new HashMap<>();
    private final List<Read> scriptWrites = new ArrayList<>();
    /** Accessors found by forwarding, by "owner.name(desc)". */
    private final Map<String, Set<Accessor>> derived = new HashMap<>();

    /** Adds one class file. */
    void add(InputStream classFile) throws IOException {
        ClassReader reader = new ClassReader(classFile);
        String self = reader.getClassName();
        if (reader.getSuperName() != null) {
            superclasses.put(self, reader.getSuperName());
        }
        char[] buf = new char[reader.getMaxStringLength()];
        for (int i = 1; i < reader.getItemCount(); i++) {
            int offset = reader.getItem(i);
            if (offset > 0 && reader.readByte(offset - 1) == 8) {          // CONSTANT_String
                Matcher m = SCRIPT_KEY.matcher((String) reader.readConst(i, buf));
                while (m.find()) {
                    scriptWrites.add(new Read(self, null, Kind.WRITE, Context.ANY, m.group(1), true, false));
                }
            }
        }
        ClassNode node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (MethodNode m : node.methods) {
            if (m.instructions.size() == 0) {
                continue;
            }
            boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
            List<Integer> mapSlots = buildsTraits(self) ? paramMapSlots(m.desc, m.signature, isStatic) : List.of();
            try {
                methods.add(new Method(self, self + "." + m.name + m.desc, calls(self, m,
                    slots(m.desc, isStatic, "Ljava/lang/String;"), mapSlots, slots(m.desc, isStatic, null))));
            } catch (AnalyzerException e) {
                throw new IOException(self + "." + m.name + m.desc, e);
            }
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
                        for (Object k : key(c, a)) {
                            if (k instanceof Integer param) {
                                changed |= derived.computeIfAbsent(m.key(), x -> new HashSet<>())
                                    .add(new Accessor(a.kind(), param, a.context()));
                            }
                        }
                    }
                }
            }
        }
        List<Read> out = new ArrayList<>(scriptWrites);
        for (Method m : methods) {
            for (Call c : m.calls()) {
                for (Accessor a : accessors(c)) {
                    for (Object k : key(c, a)) {
                        if (k instanceof String s && NAME.matcher(s).matches()) {
                            out.add(new Read(m.owner(), m.key(), a.kind(), a.context(), s, onParameter(c), c.apiChecked()));
                        }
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

    /** What the key argument of a call can be. */
    private static Set<Object> key(Call c, Accessor a) {
        return a.keyArg() < c.args().size() ? c.args().get(a.keyArg()) : Set.of();
    }

    /**
     * Whether a direct accessor call is made on one of the method's parameters. A helper passed the key,
     * such as getDefinedCards(host, "Defined", sa), counts as one.
     */
    private static boolean onParameter(Call c) {
        String target = c.target();
        if (!target.startsWith("forge/") || !ACCESSORS.containsKey(simpleName(target))) {
            return true;
        }
        return c.own();
    }

    /** What a StringBuilder.append(String) call appends, if the scan knows it; else null. */
    private static Object lastAppended(Call c) {
        if (!c.target().equals("java/lang/StringBuilder.append(Ljava/lang/String;)Ljava/lang/StringBuilder;")
                || c.args().get(0).size() != 1) {
            return null;
        }
        return c.args().get(0).iterator().next();
    }

    /** Analyses a method and collects, for each call, what its String arguments and receiver can be. */
    private static List<Call> calls(String owner, MethodNode m, List<Integer> stringSlots, List<Integer> mapSlots,
            List<Integer> paramSlots) throws AnalyzerException {
        Frame<SourceValue>[] frames = new Analyzer<>(new SourceInterpreter()).analyze(owner, m);
        Sources sources = new Sources(m.instructions, frames, stringSlots, mapSlots, paramSlots);
        List<int[]> checked = apiChecked(m.instructions);
        List<Call> calls = new ArrayList<>();
        for (int i = 0; i < m.instructions.size(); i++) {
            if (!(m.instructions.get(i) instanceof MethodInsnNode call) || frames[i] == null) {
                continue;
            }
            Frame<SourceValue> f = frames[i];
            Type[] params = Type.getArgumentTypes(call.desc);
            int first = f.getStackSize() - params.length;
            boolean map = call.owner.equals("java/util/Map");
            boolean isStatic = call.getOpcode() == Opcodes.INVOKESTATIC;
            List<Set<Object>> args = new ArrayList<>();
            int key = -1;
            for (int p = 0; p < params.length; p++) {
                String type = params[p].getDescriptor();
                if (type.equals("Ljava/lang/String;") || map && type.equals("Ljava/lang/Object;")) {
                    args.add(sources.strings(f.getStack(first + p)));
                    key = key < 0 ? first + p : key;
                }
            }
            // the trait a key is read from: the receiver, or the argument before the key of a static helper
            boolean own = key > (isStatic ? first : first - 1) && sources.own(f.getStack(key - 1));
            SourceValue receiver = isStatic ? null : f.getStack(first - 1);
            int at = i;
            calls.add(new Call(call.owner + "." + call.name + call.desc, args, own,
                receiver == null ? null : sources.paramMap(receiver),
                checked.stream().anyMatch(r -> at >= r[0] && at < r[1])));
        }
        return calls;
    }

    /** Follows a value back to where it was made: through locals, casts and dups, to a constant or parameter. */
    private record Sources(InsnList insns, Frame<SourceValue>[] frames, List<Integer> stringSlots,
                           List<Integer> mapSlots, List<Integer> paramSlots) {

        /** The constants (String) and String parameters (Integer index) a value can be. */
        Set<Object> strings(SourceValue v) {
            Set<Object> out = new LinkedHashSet<>();
            for (AbstractInsnNode p : producers(v, new HashSet<>())) {
                if (p instanceof LdcInsnNode ldc && ldc.cst instanceof String s) {
                    out.add(s);
                } else if (p instanceof VarInsnNode load && stringSlots.contains(load.var)) {
                    out.add(stringSlots.indexOf(load.var));
                }
            }
            return out;
        }

        /** Whether a value can be one of the method's parameters, or a SAME_ABILITY call on one. */
        boolean own(SourceValue v) {
            for (AbstractInsnNode p : producers(v, new HashSet<>())) {
                if (p instanceof VarInsnNode load && paramSlots.contains(load.var)
                        || p instanceof MethodInsnNode call && SAME_ABILITY.contains(call.name)
                            && call.getOpcode() != Opcodes.INVOKESTATIC && own(receiver(call))) {
                    return true;
                }
            }
            return false;
        }

        /** Whose param map a value can be: a trait's, a Map parameter holding one, or a copy of either. */
        Context paramMap(SourceValue v) {
            for (AbstractInsnNode p : producers(v, new HashSet<>())) {
                if (p instanceof VarInsnNode load && mapSlots.contains(load.var)) {
                    return Context.ANY;
                }
                if (p instanceof FieldInsnNode field && p.getOpcode() == Opcodes.GETFIELD
                        && field.name.toLowerCase(Locale.ROOT).endsWith("params")) {
                    return contextOf(field.owner);
                }
                if (p instanceof MethodInsnNode call) {
                    if (call.name.equals("getMapParams") || call.name.equals("getOriginalMapParams")) {
                        return contextOf(call.owner);
                    }
                    if (Type.getReturnType(call.desc).getDescriptor().endsWith("Map;")) {
                        Frame<SourceValue> f = frames[insns.indexOf(call)];
                        int args = Type.getArgumentTypes(call.desc).length;
                        for (int s = f.getStackSize() - args; s < f.getStackSize(); s++) {
                            Context c = paramMap(f.getStack(s));
                            if (c != null) {
                                return c;
                            }
                        }
                    }
                }
            }
            return null;
        }

        private SourceValue receiver(MethodInsnNode call) {
            Frame<SourceValue> f = frames[insns.indexOf(call)];
            return f.getStack(f.getStackSize() - Type.getArgumentTypes(call.desc).length - 1);
        }

        /**
         * The instructions that can make a value, past the ones that only move it: a load of a local is
         * followed to the stores that reach it, a cast or dup to its input. A parameter's slot stays the
         * parameter, even where the method reassigns it.
         */
        private Set<AbstractInsnNode> producers(SourceValue v, Set<AbstractInsnNode> seen) {
            Set<AbstractInsnNode> out = new LinkedHashSet<>();
            for (AbstractInsnNode p : v.insns) {
                if (!seen.add(p)) {
                    continue;
                }
                Frame<SourceValue> f = frames[insns.indexOf(p)];
                if (p instanceof VarInsnNode load && p.getOpcode() == Opcodes.ALOAD) {
                    if (paramSlots.contains(load.var)) {
                        out.add(p);
                    } else {
                        out.addAll(producers(f.getLocal(load.var), seen));
                    }
                } else if (p.getOpcode() == Opcodes.ASTORE || p.getOpcode() == Opcodes.CHECKCAST
                        || p.getOpcode() == Opcodes.DUP) {
                    out.addAll(producers(f.getStack(f.getStackSize() - 1), seen));
                } else {
                    out.add(p);
                }
            }
            return out;
        }
    }

    /**
     * The code ranges after an ability's API is checked: from {@code api == ApiType.X} or
     * {@code ApiType.X.equals(api)} to where the test jumps when it fails, and the body of a {@code switch}
     * on an ApiType. Approximate, as a condition joined to the check by || lands in the range too.
     */
    private static List<int[]> apiChecked(InsnList insns) {
        List<int[]> out = new ArrayList<>();
        boolean compare = false, equals = false;
        int switchMap = -1;
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode n = insns.get(i);
            int op = n.getOpcode();
            if (op < 0) {
                continue;                                                    // a label
            }
            if (op == Opcodes.IF_ACMPNE && compare || op == Opcodes.IFEQ && equals) {
                out.add(new int[] {i + 1, insns.indexOf(((JumpInsnNode) n).label)});
            } else if (switchMap >= 0 && i - switchMap <= 8
                    && (n instanceof TableSwitchInsnNode || n instanceof LookupSwitchInsnNode)) { // $SwitchMap[api.ordinal()]
                List<LabelNode> labels = new ArrayList<>(n instanceof TableSwitchInsnNode t ? t.labels : ((LookupSwitchInsnNode) n).labels);
                labels.add(n instanceof TableSwitchInsnNode t ? t.dflt : ((LookupSwitchInsnNode) n).dflt);
                out.add(new int[] {i, labels.stream().mapToInt(insns::indexOf).max().orElse(i)});
            }
            compare = false;
            equals = false;
            if (n instanceof FieldInsnNode field && op == Opcodes.GETSTATIC) {
                compare = field.owner.equals("forge/game/ability/ApiType");
                if (field.name.endsWith("$forge$game$ability$ApiType")) {
                    switchMap = i;
                }
            } else if (n instanceof MethodInsnNode call && op == Opcodes.INVOKEVIRTUAL) {
                equals = call.owner.equals("forge/game/ability/ApiType") && call.name.equals("equals");
            }
        }
        return out;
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

    /** "owner.name(desc)" -> "name" */
    private static String simpleName(String target) {
        int paren = target.indexOf('(');
        return target.substring(target.lastIndexOf('.', paren) + 1, paren);
    }
}
