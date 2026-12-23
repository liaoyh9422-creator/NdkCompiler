package javax.lang.model;

/**
 * SourceVersion 桩类（stub）。
 *
 * JDK 的 javax.lang.model.SourceVersion 在 Android 运行时上不存在，
 * 但 ECJ (Eclipse Compiler for Java) 的 FileSystem 类静态初始化器
 * 直接引用了此类，导致 NoClassDefFoundError 崩溃。
 *
 * 此桩类提供 ECJ 所需的最小 API 表面，使 ECJ 能在 Android 上初始化。
 * 枚举值覆盖 RELEASE_0 到 RELEASE_23，方法返回合理默认值。
 */
public enum SourceVersion {
    RELEASE_0,
    RELEASE_1,
    RELEASE_2,
    RELEASE_3,
    RELEASE_4,
    RELEASE_5,
    RELEASE_6,
    RELEASE_7,
    RELEASE_8,
    RELEASE_9,
    RELEASE_10,
    RELEASE_11,
    RELEASE_12,
    RELEASE_13,
    RELEASE_14,
    RELEASE_15,
    RELEASE_16,
    RELEASE_17,
    RELEASE_18,
    RELEASE_19,
    RELEASE_20,
    RELEASE_21,
    RELEASE_22,
    RELEASE_23;

    /**
     * 返回最新的 SourceVersion。
     */
    public static SourceVersion latest() {
        return RELEASE_21;
    }

    /**
     * 返回当前运行环境支持的最新 SourceVersion。
     * 在桩类中始终返回 RELEASE_21（匹配 ECJ 3.36.0 支持的最高版本）。
     */
    public static SourceVersion latestSupported() {
        return RELEASE_21;
    }

    /**
     * 判断字符序列是否是有效的标识符。
     */
    public static boolean isIdentifier(CharSequence name) {
        if (name == null || name.length() == 0) {
            return false;
        }
        char first = name.charAt(0);
        if (!Character.isJavaIdentifierStart(first)) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断字符序列是否是关键字或保留字。
     */
    public static boolean isKeyword(CharSequence s) {
        if (s == null || s.length() == 0) {
            return false;
        }
        String str = s.toString();
        switch (str) {
            case "abstract", "assert", "boolean", "break", "byte", "case",
                 "catch", "char", "class", "const", "continue", "default",
                 "do", "double", "else", "enum", "extends", "final",
                 "finally", "float", "for", "goto", "if", "implements",
                 "import", "instanceof", "int", "interface", "long",
                 "native", "new", "package", "private", "protected",
                 "public", "return", "short", "static", "strictfp",
                 "super", "switch", "synchronized", "this", "throw",
                 "throws", "transient", "try", "void", "volatile",
                 "while", "true", "false", "null",
                 // Java 9+ reserved words
                 "var", "yield", "record", "sealed", "permits",
                 // Restricted keywords
                 "exports", "opens", "module", "requires", "provides",
                 "with", "to", "uses", "transitive", "open":
                return true;
            default:
                return false;
        }
    }

    /**
     * 判断字符序列是否是有效的名称（可能包含点分隔的限定名）。
     */
    public static boolean isName(CharSequence name) {
        if (name == null || name.length() == 0) {
            return false;
        }
        String str = name.toString();
        String[] parts = str.split("\\.", -1);
        for (String part : parts) {
            if (!isIdentifier(part) || isKeyword(part)) {
                return false;
            }
        }
        return true;
    }
}
