package org.hydrogen.spi.conformance;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.TypeKind;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.NameAndTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-JDK bytecode guard (built on {@code java.lang.classfile}) that enforces two non-negotiable
 * invariants on every {@code StateCompliancePack} class, build output directory, or plugin JAR:
 * <ol>
 *   <li><b>Zero floating-point math:</b> no {@code float}/{@code double} fields, method descriptors,
 *       constants, opcodes, or primitive arrays ({@link java.math.BigDecimal} only);</li>
 *   <li><b>Zero forbidden package/class references:</b> no Spring, JDBC, network, filesystem, reflection,
 *       process/runtime spawning, Jackson, servlet, JPA/Hibernate, or host-module dependencies.</li>
 * </ol>
 */
public final class StatePackBytecodeGuard {

    /** Internal-name prefixes forbidden in any state compliance pack class or plugin JAR. */
    public static final List<String> FORBIDDEN_INTERNAL_PREFIXES = List.of(
            "org/springframework/",
            "java/sql/",
            "javax/sql/",
            "java/net/",
            "java/nio/file/",
            "java/lang/reflect/",
            "java/lang/ProcessBuilder",
            "java/lang/Runtime",
            "com/fasterxml/",
            "tools/jackson/",
            "jakarta/servlet/",
            "javax/servlet/",
            "jakarta/persistence/",
            "javax/persistence/",
            "org/hibernate/",
            "org/hydrogen/db/",
            "org/hydrogen/domain/",
            "org/hydrogen/web/",
            "org/hydrogen/app/");

    /** Opcodes that perform float or double arithmetic, comparison, conversion, load/store, or return. */
    private static final Pattern FLOATING_POINT_OPCODE = Pattern.compile(
            "[DF](ADD|SUB|MUL|DIV|REM|NEG|CMPL|CMPG|CONST_\\d|A?LOAD(_\\d)?|A?STORE(_\\d)?|RETURN)|[ILDF]2[DF]|[DF]2[IL]");

    /** Extracts internal class names from JVM type/method descriptors, e.g. {@code Ljava/sql/Connection;}. */
    private static final Pattern OBJECT_DESCRIPTOR_PATTERN = Pattern.compile("L([^;]+);");

    private StatePackBytecodeGuard() {}

    /** Aggregated bytecode scan report. */
    public record GuardReport(
            int classesScanned,
            int methodsScanned,
            List<String> floatingPointViolations,
            List<String> forbiddenDependencyViolations) {

        public GuardReport {
            floatingPointViolations = floatingPointViolations == null
                    ? List.of()
                    : List.copyOf(floatingPointViolations);
            forbiddenDependencyViolations = forbiddenDependencyViolations == null
                    ? List.of()
                    : List.copyOf(forbiddenDependencyViolations);
        }

        public boolean isCompliant() {
            return classesScanned > 0
                    && floatingPointViolations.isEmpty()
                    && forbiddenDependencyViolations.isEmpty();
        }

        public List<String> allViolations() {
            List<String> combined = new ArrayList<>(
                    floatingPointViolations.size() + forbiddenDependencyViolations.size());
            combined.addAll(floatingPointViolations);
            combined.addAll(forbiddenDependencyViolations);
            return List.copyOf(combined);
        }
    }

    /** Inspects a single loaded {@link Class} by reading its {@code .class} resource bytes. */
    public static GuardReport inspectClass(Class<?> type) throws IOException {
        Objects.requireNonNull(type, "type");
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("Unable to locate bytecode resource " + resource);
            }
            return inspectClassBytes(in.readAllBytes());
        }
    }

    /** Inspects raw JVM {@code .class} bytecode bytes. */
    public static GuardReport inspectClassBytes(byte[] bytecode) {
        Objects.requireNonNull(bytecode, "bytecode");
        ClassModel model = ClassFile.of().parse(bytecode);
        List<String> floatHits = new ArrayList<>();
        List<String> depHits = new ArrayList<>();
        scanModel(model, floatHits, depHits);
        return new GuardReport(1, model.methods().size(), floatHits, depHits);
    }

    /** Recursively inspects every {@code .class} file inside a compiled output directory. */
    public static GuardReport inspectDirectory(Path classesRoot) throws IOException {
        Objects.requireNonNull(classesRoot, "classesRoot");
        if (!Files.isDirectory(classesRoot)) {
            throw new IllegalArgumentException("Not a directory: " + classesRoot);
        }
        List<Path> classFiles;
        try (Stream<Path> walk = Files.walk(classesRoot)) {
            classFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .sorted()
                    .toList();
        }
        int classes = 0;
        int methods = 0;
        List<String> floatHits = new ArrayList<>();
        List<String> depHits = new ArrayList<>();
        for (Path file : classFiles) {
            ClassModel model = ClassFile.of().parse(Files.readAllBytes(file));
            classes++;
            methods += model.methods().size();
            scanModel(model, floatHits, depHits);
        }
        return new GuardReport(classes, methods, floatHits, depHits);
    }

    /** Inspects every {@code .class} entry inside a plugin JAR archive. */
    public static GuardReport inspectJar(Path jarPath) throws IOException {
        Objects.requireNonNull(jarPath, "jarPath");
        if (!Files.isRegularFile(jarPath)) {
            throw new IllegalArgumentException("Not a regular JAR file: " + jarPath);
        }
        int classes = 0;
        int methods = 0;
        List<String> floatHits = new ArrayList<>();
        List<String> depHits = new ArrayList<>();
        try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                    continue;
                }
                if (entry.getName().equals("module-info.class") || entry.getName().endsWith("/module-info.class")) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = jar.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                ClassModel model = ClassFile.of().parse(bytes);
                classes++;
                methods += model.methods().size();
                scanModel(model, floatHits, depHits);
            }
        }
        return new GuardReport(classes, methods, floatHits, depHits);
    }

    /** Fails closed with {@link AssertionError} if any bytecode violation is found or zero classes were scanned. */
    public static void assertCompliant(GuardReport report, String subject) {
        Objects.requireNonNull(report, "report");
        if (report.classesScanned() <= 0) {
            throw new AssertionError("StatePackBytecodeGuard scanned 0 classes for " + subject);
        }
        if (!report.isCompliant()) {
            StringBuilder sb = new StringBuilder();
            sb.append("StatePackBytecodeGuard violations for ").append(subject).append(':');
            for (String v : report.floatingPointViolations()) {
                sb.append("\n  [FLOAT/DOUBLE] ").append(v);
            }
            for (String v : report.forbiddenDependencyViolations()) {
                sb.append("\n  [FORBIDDEN-DEP] ").append(v);
            }
            throw new AssertionError(sb.toString());
        }
    }

    public static void assertClassCompliant(Class<?> type) throws IOException {
        assertCompliant(inspectClass(type), type.getName());
    }

    public static void assertDirectoryCompliant(Path classesRoot) throws IOException {
        assertCompliant(inspectDirectory(classesRoot), classesRoot.toString());
    }

    public static void assertJarCompliant(Path jarPath) throws IOException {
        assertCompliant(inspectJar(jarPath), jarPath.getFileName().toString());
    }

    // ---- Bytecode inspection internals -----------------------------------------------------------------

    private static void scanModel(ClassModel model, List<String> floatHits, List<String> depHits) {
        String owner = model.thisClass().asInternalName();
        Set<String> seenDeps = new LinkedHashSet<>();

        // 1. Constant pool scan for forbidden class references and descriptors
        for (PoolEntry entry : model.constantPool()) {
            if (entry instanceof ClassEntry ce) {
                checkInternalType(owner, "constant pool class", ce.asInternalName(), seenDeps);
            } else if (entry instanceof NameAndTypeEntry nte) {
                checkDescriptorReferences(owner, "member descriptor", nte.type().stringValue(), seenDeps);
            }
        }

        // 2. Superclass & interfaces
        model.superclass().ifPresent(sc -> checkInternalType(owner, "superclass", sc.asInternalName(), seenDeps));
        for (ClassEntry iface : model.interfaces()) {
            checkInternalType(owner, "interface", iface.asInternalName(), seenDeps);
        }

        // 3. Fields (floating point + forbidden types)
        for (FieldModel field : model.fields()) {
            String desc = field.fieldTypeSymbol().descriptorString();
            String fieldName = field.fieldName().stringValue();
            if (hasPrimitiveFloatingPoint(desc)) {
                floatHits.add(owner + " field " + fieldName + " has floating-point type " + desc);
            }
            checkDescriptorReferences(owner, "field " + fieldName, desc, seenDeps);
        }

        // 4. Methods & Code instructions
        for (MethodModel method : model.methods()) {
            String where = owner + "." + method.methodName().stringValue();
            String desc = method.methodTypeSymbol().descriptorString();
            if (hasPrimitiveFloatingPoint(desc)) {
                floatHits.add(where + " has floating-point descriptor " + desc);
            }
            checkDescriptorReferences(owner, "method " + method.methodName().stringValue(), desc, seenDeps);

            for (CodeElement element : method.code().map(CodeModel::elementList).orElse(List.of())) {
                if (!(element instanceof Instruction inst)) {
                    continue;
                }
                String opName = inst.opcode().name();
                if (FLOATING_POINT_OPCODE.matcher(opName).matches()) {
                    floatHits.add(where + " uses floating-point opcode " + opName);
                }
                switch (element) {
                    case ConstantInstruction c when c.constantValue() instanceof Double d ->
                            floatHits.add(where + " loads double constant " + d + " (" + opName + ")");
                    case ConstantInstruction c when c.constantValue() instanceof Float f ->
                            floatHits.add(where + " loads float constant " + f + " (" + opName + ")");
                    case InvokeInstruction inv -> {
                        String invDesc = inv.typeSymbol().descriptorString();
                        if (hasPrimitiveFloatingPoint(invDesc)) {
                            floatHits.add(where + " invokes " + inv.name().stringValue() + invDesc);
                        }
                        checkInternalType(owner, where + " invokes", inv.owner().asInternalName(), seenDeps);
                        checkDescriptorReferences(owner, where + " invokes", invDesc, seenDeps);
                    }
                    case InvokeDynamicInstruction indy -> {
                        String indyDesc = indy.typeSymbol().descriptorString();
                        if (hasPrimitiveFloatingPoint(indyDesc)) {
                            floatHits.add(where + " invokedynamic " + indyDesc);
                        }
                        checkDescriptorReferences(owner, where + " invokedynamic", indyDesc, seenDeps);
                    }
                    case FieldInstruction f -> {
                        String fDesc = f.typeSymbol().descriptorString();
                        if (hasPrimitiveFloatingPoint(fDesc)) {
                            floatHits.add(where + " accesses field " + f.name().stringValue() + " of type " + fDesc);
                        }
                        checkInternalType(owner, where + " field access", f.owner().asInternalName(), seenDeps);
                        checkDescriptorReferences(owner, where + " field access", fDesc, seenDeps);
                    }
                    case NewPrimitiveArrayInstruction arr
                            when arr.typeKind() == TypeKind.DOUBLE || arr.typeKind() == TypeKind.FLOAT ->
                            floatHits.add(where + " uses NEWARRAY " + arr.typeKind().name().toLowerCase());
                    default -> { }
                }
            }
        }

        depHits.addAll(seenDeps);
    }

    private static boolean hasPrimitiveFloatingPoint(String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) {
            return false;
        }
        String stripped = descriptor.replaceAll("L[^;]*;", "");
        return stripped.indexOf('D') >= 0 || stripped.indexOf('F') >= 0;
    }

    private static void checkDescriptorReferences(
            String owner, String context, String descriptor, Set<String> seenDeps) {
        if (descriptor == null || descriptor.isEmpty()) {
            return;
        }
        Matcher matcher = OBJECT_DESCRIPTOR_PATTERN.matcher(descriptor);
        while (matcher.find()) {
            checkInternalType(owner, context, matcher.group(1), seenDeps);
        }
    }

    private static void checkInternalType(
            String owner, String context, String rawInternalName, Set<String> seenDeps) {
        if (rawInternalName == null || rawInternalName.isEmpty()) {
            return;
        }
        String normalized = rawInternalName;
        while (normalized.startsWith("[")) {
            normalized = normalized.substring(1);
        }
        if (normalized.startsWith("L") && normalized.endsWith(";")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        for (String forbidden : FORBIDDEN_INTERNAL_PREFIXES) {
            if (forbidden.endsWith("/")
                    ? normalized.startsWith(forbidden)
                    : (normalized.equals(forbidden) || normalized.startsWith(forbidden + "$"))) {
                seenDeps.add(owner + " (" + context + ") references forbidden type " + normalized.replace('/', '.'));
                return;
            }
        }
    }
}
