package forge.gui.card;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds the card-script params the engine reads by looking at its bytecode, without loading any class.
 * {@code sa.getParam("NumCards")} compiles to {@code ldc "NumCards"} followed by the call, so the
 * constant in the key position of a param accessor call is a param. The call also names the receiver's
 * type, which says whose param it is: {@code t.getParam("Destination")} on a Trigger reads a trigger
 * param even inside AbilityUtils. Methods that pass one of their own String arguments on to the key
 * position, such as {@code getDefinedPlayersOrTargeted(sa, "TokenOwner")}, become accessors too.
 *
 * A model of the operand stack and locals gives each call's arguments as the constants (and String
 * parameters) they may be, so a key chosen by a conditional yields each of its constants. Keys held in
 * non-constant fields or built at runtime are missed.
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
     * A call: for each String argument, what it may be, a constant (String) or the caller's n-th String
     * parameter (Integer); whether it's made on one of the caller's parameters, and whose param map it's
     * made on, if it's made on one.
     */
    private record Call(String target, List<Set<Object>> args, boolean onParameter, Context paramMap,
                        boolean apiChecked) { }
    /** A value that may be one of the method's own parameters (or a SAME_ABILITY call on one). */
    private static final Object OWN = new Object();
    /** The operand stack, one entry per slot (a long or double takes two), and the locals. */
    private record Frame(List<Set<Object>> stack, Map<Integer, Set<Object>> locals) { }
    private record Method(String owner, String key, List<Call> calls) { }
    private record Accessor(Kind kind, int keyArg, Context context) { }

    private final List<Method> methods = new ArrayList<>();
    private final Map<String, String> superclasses = new HashMap<>();
    private final List<Read> scriptWrites = new ArrayList<>();
    /** Accessors found by forwarding, by "owner.name(desc)". */
    private final Map<String, Set<Accessor>> derived = new HashMap<>();

    /** Adds one class file. */
    void add(InputStream classFile) throws IOException {
        DataInputStream in = new DataInputStream(classFile);
        in.skipBytes(8);
        int count = in.readUnsignedShort();
        Object[] cp = new Object[count];
        int[][] refs = new int[count][];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> cp[i] = in.readUTF();
                case 7, 8 -> refs[i] = new int[] {tag, in.readUnsignedShort()};
                case 16, 19, 20 -> in.skipBytes(2);
                case 15 -> in.skipBytes(3);
                case 9, 10, 11, 12, 18 -> refs[i] = new int[] {tag, in.readUnsignedShort(), in.readUnsignedShort()};
                case 3, 4, 17 -> in.skipBytes(4);
                case 5, 6 -> { in.skipBytes(8); i++; }
                default -> throw new IOException("bad constant pool tag " + tag);
            }
        }
        in.skipBytes(2);
        String self = (String) cp[refs[in.readUnsignedShort()][1]];
        int superIndex = in.readUnsignedShort();
        if (superIndex != 0) {
            superclasses.put(self, (String) cp[refs[superIndex][1]]);
        }
        for (int i = 1; i < count; i++) {
            if (refs[i] != null && refs[i][0] == 8) {
                Matcher m = SCRIPT_KEY.matcher((String) cp[refs[i][1]]);
                while (m.find()) {
                    scriptWrites.add(new Read(self, null, Kind.WRITE, Context.ANY, m.group(1), true, false));
                }
            }
        }
        in.skipBytes(2 * in.readUnsignedShort());
        skipMembers(in);
        int methodCount = in.readUnsignedShort();
        for (int m = 0; m < methodCount; m++) {
            int access = in.readUnsignedShort();
            String name = (String) cp[in.readUnsignedShort()];
            String desc = (String) cp[in.readUnsignedShort()];
            int attrs = in.readUnsignedShort();
            byte[] code = null;
            int[] handlers = null;
            String signature = null;
            for (int a = 0; a < attrs; a++) {
                String attr = (String) cp[in.readUnsignedShort()];
                int len = in.readInt();
                if (attr.equals("Code")) {
                    in.skipBytes(4);
                    code = new byte[in.readInt()];
                    in.readFully(code);
                    handlers = new int[in.readUnsignedShort() * 3];
                    for (int h = 0; h < handlers.length; h += 3) {
                        handlers[h] = in.readUnsignedShort();
                        handlers[h + 1] = in.readUnsignedShort();
                        handlers[h + 2] = in.readUnsignedShort();
                        in.skipBytes(2);
                    }
                    in.skipBytes(len - 10 - code.length - handlers.length / 3 * 8);
                } else if (attr.equals("Signature")) {
                    signature = (String) cp[in.readUnsignedShort()];
                } else {
                    in.skipBytes(len);
                }
            }
            if (code != null) {
                boolean isStatic = (access & 0x0008) != 0;
                methods.add(new Method(self, self + "." + name + desc, calls(code, handlers, cp, refs,
                    slots(desc, isStatic, "Ljava/lang/String;"),
                    buildsTraits(self) ? paramMapSlots(desc, signature, isStatic) : List.of(),
                    slots(desc, isStatic, null), apiChecked(code, cp, refs))));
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
                boolean script = lastAppended(calls.get(i + 1)).stream().anyMatch(v -> v instanceof String s && s.startsWith("$"));
                for (Object v : lastAppended(calls.get(i))) {
                    if (script && v instanceof Integer param) {
                        derived.computeIfAbsent(m.key(), x -> new HashSet<>()).add(new Accessor(Kind.WRITE, param, Context.ANY));
                    }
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
                        for (Object v : key(c, a)) {
                            if (v instanceof Integer param) {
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
                    for (Object v : key(c, a)) {
                        if (v instanceof String s && NAME.matcher(s).matches()) {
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

    /** What the key argument of a call may be: one of its String arguments (a Map's Object key). */
    private static Set<Object> key(Call c, Accessor a) {
        return a.keyArg() < c.args().size() ? c.args().get(a.keyArg()) : Set.of();
    }

    /**
     * Whether a direct accessor call is made on one of the method's parameters. A helper passed the key,
     * such as getDefinedCards(host, "Defined", sa), counts as one.
     */
    private static boolean onParameter(Call c) {
        String target = c.target();
        return !target.startsWith("forge/") || !ACCESSORS.containsKey(simpleName(target)) || c.onParameter();
    }

    /** What a StringBuilder.append(String) call may append, if the scan knows it; else nothing. */
    private static Set<Object> lastAppended(Call c) {
        return c.target().equals("java/lang/StringBuilder.append(Ljava/lang/String;)Ljava/lang/StringBuilder;")
            ? c.args().get(0) : Set.of();
    }

    /** Slots each opcode pops and pushes (JVMS 6.5); the ones that depend on an operand are handled in walk(). */
    private static final String POPS = "0000000000000000000000000000000000000000000000222222221212111112222111122221111343433331200000002424242424242424242412122323232424240111222111222111422441111112222222200011121210000000000011111111001100";
    private static final String PUSHES = "0111111112211122111121212111112222111122221111121211110000000000000000000000000000000000000000001212121212121212121212121212121212120212112122121111111110000000000000001000000000000000000111101100000001";

    /**
     * Walks the bytecode with a model of the operand stack and the locals, collecting what each call is
     * made on and can take a key from. Each value is the set of things it may be, empty when the scan can't
     * name it. A forward jump carries its frame to its target, where the frames meeting there are united,
     * so {@code cond ? "A" : "B"} leaves one value that may be either. A jump back to a loop's start is
     * carried into another walk, until a walk finds nothing new.
     */
    private static List<Call> calls(byte[] code, int[] handlers, Object[] cp, int[][] refs, List<Integer> stringSlots,
            List<Integer> mapSlots, List<Integer> paramSlots, List<int[]> apiChecked) {
        List<Call> calls = new ArrayList<>();
        Map<Integer, Frame> loops = new HashMap<>();
        for (Map<Integer, Frame> before = null; !loops.equals(before); ) {
            before = new HashMap<>(loops);
            calls.clear();
            walk(calls, loops, code, handlers, cp, refs, stringSlots, mapSlots, paramSlots, apiChecked);
        }
        return calls;
    }

    private static void walk(List<Call> calls, Map<Integer, Frame> loops, byte[] code, int[] handlers, Object[] cp,
            int[][] refs, List<Integer> stringSlots, List<Integer> mapSlots, List<Integer> paramSlots, List<int[]> apiChecked) {
        List<Set<Object>> stack = new ArrayList<>();
        Map<Integer, Set<Object>> locals = new HashMap<>();
        paramSlots.forEach(slot -> locals.put(slot, Set.of(OWN)));
        mapSlots.forEach(slot -> locals.put(slot, Set.of(Context.ANY)));
        stringSlots.forEach(slot -> locals.put(slot, Set.of(stringSlots.indexOf(slot))));
        Map<Integer, Frame> frames = new HashMap<>(loops);
        boolean reached = true;
        for (int pc = 0; pc < code.length; pc += length(code, pc)) {
            Frame jumped = frames.remove(pc);
            if (!reached) {
                if (jumped == null) {
                    continue;                                                // no path reaches it yet
                }
                stack.clear();
                stack.addAll(jumped.stack());
                locals.clear();
                locals.putAll(jumped.locals());
            } else if (jumped != null) {
                Frame joined = join(jumped, new Frame(stack, locals));
                stack = joined.stack();
                locals.putAll(joined.locals());
            }
            reached = true;
            for (int h = 0; h < handlers.length; h += 3) {
                if (pc >= handlers[h] && pc < handlers[h + 1]) {
                    flow(frames, handlers[h + 2], List.of(Set.of()), locals);
                }
            }
            int op = code[pc] & 0xff;
            boolean wide = op == 0xc4;
            if (wide) {
                op = code[pc + 1] & 0xff;
            }
            int slot = wide ? u2(code, pc + 2) : code.length > pc + 1 ? code[pc + 1] & 0xff : 0;
            switch (op) {
                case 0x12, 0x13 -> {                                         // ldc, ldc_w
                    int[] r = refs[op == 0x12 ? code[pc + 1] & 0xff : u2(code, pc + 1)];
                    stack.add(r != null && r[0] == 8 ? Set.of(cp[r[1]]) : Set.of());
                }
                case 0x19 -> stack.add(locals.getOrDefault(slot, Set.of()));           // aload
                case 0x2a, 0x2b, 0x2c, 0x2d -> stack.add(locals.getOrDefault(op - 0x2a, Set.of()));
                case 0x3a -> locals.put(slot, pop(stack, 1));                           // astore
                case 0x4b, 0x4c, 0x4d, 0x4e -> locals.put(op - 0x4b, pop(stack, 1));
                case 0x59, 0x5a, 0x5b, 0x5c, 0x5d, 0x5e -> {                 // dup, dup_x1, dup_x2, dup2, ...
                    int n = op < 0x5c ? 1 : 2;
                    int at = stack.size() - n - (op - 0x59) % 3;
                    if (at < 0) {
                        throw new IllegalStateException("stack model underflow");
                    }
                    stack.addAll(at, List.copyOf(stack.subList(stack.size() - n, stack.size())));
                }
                case 0x5f -> {                                               // swap
                    Set<Object> top = pop(stack, 1);
                    stack.add(stack.size() - 1, top);
                }
                case 0xc0 -> { }                                             // checkcast keeps the value
                case 0xb2, 0xb3, 0xb4, 0xb5 -> {                             // get/putstatic, get/putfield
                    int[] fref = refs[u2(code, pc + 1)];
                    int[] nat = refs[fref[2]];
                    int size = "JD".contains(((String) cp[nat[2]]).substring(0, 1)) ? 2 : 1;
                    pop(stack, (op % 2 == 1 ? size : 0) + (op >= 0xb4 ? 1 : 0));
                    if (op % 2 == 0) {
                        boolean params = op == 0xb4 && ((String) cp[nat[1]]).toLowerCase(Locale.ROOT).endsWith("params");
                        stack.add(params ? Set.of(contextOf((String) cp[refs[fref[1]][1]])) : Set.of()); // this.mapParams
                        if (size == 2) {
                            stack.add(Set.of());
                        }
                    }
                }
                case 0xb6, 0xb7, 0xb8, 0xb9, 0xba -> {                       // invoke*
                    int[] mref = refs[u2(code, pc + 1)];
                    int[] nat = refs[mref[2]];
                    String name = (String) cp[nat[1]];
                    String desc = (String) cp[nat[2]];
                    String owner = op == 0xba ? "" : (String) cp[refs[mref[1]][1]];
                    List<String> types = paramTypes(desc);
                    List<Set<Object>> strings = new ArrayList<>();
                    Set<Object> on = new HashSet<>();
                    for (int i = types.size() - 1; i >= 0; i--) {
                        String type = types.get(i);
                        Set<Object> arg = pop(stack, type.equals("J") || type.equals("D") ? 2 : 1);
                        if (type.equals("Ljava/lang/String;") || owner.equals("java/util/Map") && type.equals("Ljava/lang/Object;")) {
                            strings.add(0, arg);
                        }
                        on.addAll(arg);
                    }
                    if (op != 0xb8 && op != 0xba) {
                        on = pop(stack, 1);                                  // a call is made on its receiver; a static helper's, on any argument
                    }
                    boolean own = on.contains(OWN);
                    Context paramMap = (Context) on.stream().filter(Context.class::isInstance).findFirst().orElse(null);
                    if (op != 0xba) {
                        int at = pc;
                        calls.add(new Call(owner + "." + name + desc, strings, own, paramMap,
                            apiChecked.stream().anyMatch(r -> at >= r[0] && at < r[1])));
                    }
                    if (desc.endsWith(")J") || desc.endsWith(")D")) {
                        stack.add(Set.of());
                        stack.add(Set.of());
                    } else if (name.equals("getMapParams") || name.equals("getOriginalMapParams")) {
                        stack.add(Set.of(contextOf(owner)));                 // a trait's param map
                    } else if (desc.endsWith("Map;") && paramMap != null) {
                        stack.add(Set.of(paramMap));                         // a copy of one
                    } else if (!desc.endsWith(")V")) {
                        stack.add(own && SAME_ABILITY.contains(name) ? Set.of(OWN) : Set.of());
                    }
                }
                case 0xc5 -> {                                               // multianewarray
                    pop(stack, code[pc + 3] & 0xff);
                    stack.add(Set.of());
                }
                default -> {
                    pop(stack, POPS.charAt(op) - '0');
                    for (int i = PUSHES.charAt(op) - '0'; i > 0; i--) {
                        stack.add(Set.of());
                    }
                    if (op >= 0x36 && op <= 0x4a) {                          // a store reuses the slot
                        locals.remove(op <= 0x39 ? slot : (op - 0x3b) % 4);
                    }
                }
            }
            if (op >= 0x99 && op <= 0xa7 || op == 0xc6 || op == 0xc7) {      // if*, goto
                flow(frames, pc + (short) u2(code, pc + 1), stack, locals);
            } else if (op == 0xc8) {                                         // goto_w
                flow(frames, pc + s4(code, pc + 1), stack, locals);
            } else if (op == 0xaa || op == 0xab) {                           // tableswitch, lookupswitch
                int p = (pc + 4) & ~3;
                flow(frames, pc + s4(code, p), stack, locals);
                int n = op == 0xaa ? s4(code, p + 8) - s4(code, p + 4) + 1 : s4(code, p + 4);
                for (int i = 0; i < n; i++) {
                    flow(frames, pc + s4(code, op == 0xaa ? p + 12 + 4 * i : p + 12 + 8 * i), stack, locals);
                }
            }
            reached = !(op == 0xa7 || op == 0xc8 || op >= 0xaa && op <= 0xb1 || op == 0xbf);
        }
        frames.forEach((target, frame) -> loops.merge(target, frame, ParamReadScanner::join));
    }

    /** Pops n slots, returning the deepest (the value, whether it takes one slot or two). */
    private static Set<Object> pop(List<Set<Object>> stack, int n) {
        if (stack.size() < n) {
            throw new IllegalStateException("stack model underflow");
        }
        Set<Object> value = Set.of();
        for (; n > 0; n--) {
            value = stack.remove(stack.size() - 1);
        }
        return value;
    }

    /** Carries a frame to the target of a jump. */
    private static void flow(Map<Integer, Frame> frames, int target, List<Set<Object>> stack, Map<Integer, Set<Object>> locals) {
        frames.merge(target, new Frame(new ArrayList<>(stack), new HashMap<>(locals)), ParamReadScanner::join);
    }

    /** Two frames meeting at an instruction: each value may be what it is in either. */
    private static Frame join(Frame a, Frame b) {
        if (a.stack().size() != b.stack().size()) {
            throw new IllegalStateException("stack model heights differ at a join");
        }
        List<Set<Object>> stack = new ArrayList<>();
        for (int i = 0; i < a.stack().size(); i++) {
            stack.add(union(a.stack().get(i), b.stack().get(i)));
        }
        Map<Integer, Set<Object>> locals = new HashMap<>(a.locals());
        b.locals().forEach((slot, value) -> locals.merge(slot, value, ParamReadScanner::union));
        return new Frame(stack, locals);
    }

    private static Set<Object> union(Set<Object> a, Set<Object> b) {
        Set<Object> out = new HashSet<>(a);
        out.addAll(b);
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

    /**
     * The code ranges after an ability's API is checked: from {@code api == ApiType.X} or
     * {@code ApiType.X.equals(api)} to where the test jumps when it fails, and the body of a {@code switch}
     * on an ApiType. Approximate, as a condition joined to the check by || lands in the range too.
     */
    private static List<int[]> apiChecked(byte[] code, Object[] cp, int[][] refs) {
        List<int[]> out = new ArrayList<>();
        boolean compare = false, equals = false;
        int switchMap = -1;
        for (int pc = 0; pc < code.length; pc += length(code, pc)) {
            int op = code[pc] & 0xff;
            if (op == 0xa6 && compare || op == 0x99 && equals) {             // if_acmpne, ifeq
                out.add(new int[] {pc + 3, pc + (short) u2(code, pc + 1)});
            } else if ((op == 0xaa || op == 0xab) && switchMap >= 0 && pc - switchMap <= 16) { // $SwitchMap[api.ordinal()]
                int p = (pc + 4) & ~3;
                int end = pc + s4(code, p);
                int n = op == 0xaa ? s4(code, p + 8) - s4(code, p + 4) + 1 : s4(code, p + 4);
                for (int i = 0; i < n; i++) {
                    end = Math.max(end, pc + s4(code, op == 0xaa ? p + 12 + 4 * i : p + 12 + 8 * i));
                }
                out.add(new int[] {pc, end});
            }
            compare = false;
            equals = false;
            if (op == 0xb2) {                                                // getstatic
                int[] fref = refs[u2(code, pc + 1)];
                String owner = (String) cp[refs[fref[1]][1]];
                String field = (String) cp[refs[fref[2]][1]];
                compare = owner.equals("forge/game/ability/ApiType");
                if (field.endsWith("$forge$game$ability$ApiType")) {
                    switchMap = pc;
                }
            } else if (op == 0xb6) {                                         // invokevirtual
                int[] mref = refs[u2(code, pc + 1)];
                equals = cp[refs[mref[1]][1]].equals("forge/game/ability/ApiType")
                    && cp[refs[mref[2]][1]].equals("equals");
            }
        }
        return out;
    }

    /** "owner.name(desc)" -> "name" */
    private static String simpleName(String target) {
        int paren = target.indexOf('(');
        return target.substring(target.lastIndexOf('.', paren) + 1, paren);
    }

    /** Instruction length (JVMS 6.5). */
    private static int length(byte[] code, int pc) {
        int op = code[pc] & 0xff;
        switch (op) {
            case 0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3a, 0xa9, 0xbc:
                return 2;
            case 0x11, 0x13, 0x14, 0x84, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xbb, 0xbd, 0xc0, 0xc1, 0xc6, 0xc7:
                return 3;
            case 0xc5:
                return 4;
            case 0xb9, 0xba, 0xc8, 0xc9:
                return 5;
            case 0xc4:
                return (code[pc + 1] & 0xff) == 0x84 ? 6 : 4;
            case 0xaa: {
                int p = (pc + 4) & ~3;
                return p + 12 + 4 * (s4(code, p + 8) - s4(code, p + 4) + 1) - pc;
            }
            case 0xab: {
                int p = (pc + 4) & ~3;
                return p + 8 + 8 * s4(code, p + 4) - pc;
            }
            default:
                return op >= 0x99 && op <= 0xa8 ? 3 : 1;
        }
    }

    private static void skipMembers(DataInputStream in) throws IOException {
        int n = in.readUnsignedShort();
        for (int i = 0; i < n; i++) {
            in.skipBytes(6);
            int attrs = in.readUnsignedShort();
            for (int a = 0; a < attrs; a++) {
                in.skipBytes(2);
                in.skipBytes(in.readInt());
            }
        }
    }

    private static int u2(byte[] b, int i) {
        return ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
    }

    private static int s4(byte[] b, int i) {
        return (b[i] << 24) | ((b[i + 1] & 0xff) << 16) | ((b[i + 2] & 0xff) << 8) | (b[i + 3] & 0xff);
    }
}
