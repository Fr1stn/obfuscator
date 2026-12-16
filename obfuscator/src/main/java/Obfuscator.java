import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

/**
 * Обфускатор Java-файлов: удаляет комментарии и лишние пробелы,
 * переименовывает класс (и файл) и объявленные идентификаторы.
 * Использование: java Obfuscator <директория>
 * Результат пишется в поддиректорию "obfuscated".
 */
public class Obfuscator {

    /** Типы лексем */
    enum Type { IDENT, KEYWORD, NUMBER, STRING, CHAR, OP }

    /** Лексема: тип и текст */
    static final class Token {
        final Type type;
        String text;

        Token(Type type, String text) {
            this.type = type;
            this.text = text;
        }
    }

    /** Ключевые слова Java. Их не трогаем. */
    static final Set<String> KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
            "volatile", "while", "true", "false", "null", "var", "record", "yield", "sealed", "permits");

    /** Примитивные типы: после них в объявлении идёт имя переменной или метода */
    static final Set<String> PRIMITIVES = Set.of(
            "boolean", "byte", "char", "double", "float", "int", "long", "short", "void");

    /**
     * Имена, которые нельзя переименовывать: они переопределяют методы библиотек
     * или являются точкой входа. Иначе программа перестанет работать.
     */
    static final Set<String> KEEP = Set.of(
            "main", "args", "run", "toString", "equals", "hashCode", "compareTo", "close",
            "length", "get", "set", "iterator", "hasNext", "next", "call", "clone", "finalize");

    /** Символы, после которых разделитель (пробел) может понадобиться, чтобы не слить два оператора */
    static final String OP_CHARS = "+-*/&|<>=!%^";

    /** Многосимвольные операторы. Длинные идут первыми, чтобы сравнение было жадным. */
    static final String[] OPS = {
            ">>>=", ">>>", "<<=", ">>=", "...",
            "->", "::", "++", "--", "&&", "||", "==", "!=", "<=", ">=",
            "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<", ">>"
    };

    /** Символы для объявления: после имени объявления стоит один из них */
    static final Set<String> DECL_END = Set.of("=", ";", ",", ")", "(", "{", ":");

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.out.println("Использование: java Obfuscator <директория>");
            return;
        }
        Path dir = Paths.get(args[0]);
        Path outDir = dir.resolve("obfuscated");
        Files.createDirectories(outDir);

        // Собираем список .java-файлов из указанной директории (без подкаталогов)
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                processFile(file, outDir);
            }
        }
    }

    /** Обрабатывает один файл и записывает результат в outDir */
    static void processFile(Path file, Path outDir) throws Exception {
        String source = Files.readString(file);

        // 1. Лексический разбор: комментарии и пробелы отбрасываются
        List<Token> tokens = tokenize(source);

        // 2. Находим имя класса (предпочтительно публичного)
        String oldClass = findClassName(tokens);

        // 3. Строим карту «старое имя -> новое имя»
        Map<String, String> rename = buildRenameMap(tokens, oldClass);

        // 4. Заменяем идентификаторы. Каждая лексема обрабатывается один раз.
        for (Token t : tokens) {
            if (t.type == Type.IDENT && rename.containsKey(t.text)) {
                t.text = rename.get(t.text);
            }
        }

        // 5. Имя файла совпадает с новым именем класса (иначе публичный класс не скомпилируется)
        String baseName = file.getFileName().toString().replace(".java", "");
        String newName = (oldClass != null) ? rename.get(oldClass) : baseName;
        Files.writeString(outDir.resolve(newName + ".java"), emit(tokens));

        System.out.printf("%s -> %s.java | класс: %s -> %s | идентификаторов: %d%n",
                file.getFileName(), newName, oldClass, newName, rename.size());
    }

    /** Разбивает исходный текст на лексемы, отбрасывая комментарии и пробелы */
    static List<Token> tokenize(String src) {
        List<Token> out = new ArrayList<>();
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);

            // Пробельные символы пропускаем
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Однострочный комментарий: до конца строки
            if (src.startsWith("//", i)) {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            // Многострочный комментарий: до */
            if (src.startsWith("/*", i)) {
                int end = src.indexOf("*/", i + 2);
                i = (end < 0) ? n : end + 2;
                continue;
            }
            // Текстовый блок """..."""
            if (src.startsWith("\"\"\"", i)) {
                int end = src.indexOf("\"\"\"", i + 3);
                end = (end < 0) ? n : end + 3;
                out.add(new Token(Type.STRING, src.substring(i, end)));
                i = end;
                continue;
            }
            // Строковый и символьный литералы: внутри ничего не меняем
            if (c == '"' || c == '\'') {
                int start = i++;
                while (i < n && src.charAt(i) != c) {
                    if (src.charAt(i) == '\\') i++; // пропускаем экранированный символ
                    i++;
                }
                i++; // закрывающая кавычка
                out.add(new Token(c == '"' ? Type.STRING : Type.CHAR,
                        src.substring(start, Math.min(i, n))));
                continue;
            }
            // Идентификатор или ключевое слово
            if (isIdentStart(c)) {
                int start = i;
                while (i < n && isIdentPart(src.charAt(i))) i++;
                String w = src.substring(start, i);
                out.add(new Token(KEYWORDS.contains(w) ? Type.KEYWORD : Type.IDENT, w));
                continue;
            }
            // Число (включая 1.5, 0xFF, 10L)
            if (Character.isDigit(c)) {
                int start = i;
                while (i < n && (isIdentPart(src.charAt(i)) || src.charAt(i) == '.')) i++;
                out.add(new Token(Type.NUMBER, src.substring(start, i)));
                continue;
            }
            // Оператор: сначала ищем многосимвольный, иначе берём один символ
            String op = null;
            for (String candidate : OPS) {
                if (src.startsWith(candidate, i)) {
                    op = candidate;
                    break;
                }
            }
            if (op == null) op = String.valueOf(c);
            out.add(new Token(Type.OP, op));
            i += op.length();
        }
        return out;
    }

    /** Ищет имя класса: сначала публичный, иначе первый найденный */
    static String findClassName(List<Token> tokens) {
        String first = null;
        for (int i = 0; i + 1 < tokens.size(); i++) {
            Token t = tokens.get(i);
            Token next = tokens.get(i + 1);
            if (t.type == Type.KEYWORD && t.text.equals("class") && next.type == Type.IDENT) {
                boolean isPublic = i > 0 && tokens.get(i - 1).text.equals("public");
                if (isPublic) return next.text;
                if (first == null) first = next.text;
            }
        }
        return first;
    }

    /**
     * Строит карту переименования.
     * Объявлением считаем идентификатор, перед которым стоит тип,
     * а после которого идёт '=', ';', ',', ')', '(', '{' или ':'.
     */
    static Map<String, String> buildRenameMap(List<Token> tokens, String oldClass) {
        Set<String> declared = new LinkedHashSet<>();
        if (oldClass != null) declared.add(oldClass); // имя класса и конструкторы

        for (int i = 1; i + 1 < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.type != Type.IDENT || KEEP.contains(t.text)) continue;
            Token prev = tokens.get(i - 1);
            Token next = tokens.get(i + 1);

            boolean typeBefore = prev.type == Type.IDENT
                    || (prev.type == Type.KEYWORD && PRIMITIVES.contains(prev.text))
                    || prev.text.endsWith(">")   // обобщённые типы: List<T> x
                    || prev.text.equals("]");    // массивы: String[] x
            boolean declEnd = next.type == Type.OP && DECL_END.contains(next.text);

            if (typeBefore && declEnd) declared.add(t.text);
        }

        // Все уже занятые имена: новые имена не должны с ними совпадать
        Set<String> used = new HashSet<>();
        for (Token t : tokens) {
            if (t.type == Type.IDENT || t.type == Type.KEYWORD) used.add(t.text);
        }

        List<String> names = generateNames(declared.size(), used);
        Map<String, String> map = new HashMap<>();
        int k = 0;
        for (String old : declared) map.put(old, names.get(k++));
        return map;
    }

    /**
     * Генерирует короткие имена: однобуквенные, если их хватает,
     * иначе двухбуквенные. Пропускает занятые имена и ключевые слова.
     */
    static List<String> generateNames(int count, Set<String> used) {
        List<String> singles = new ArrayList<>();
        for (char c = 'a'; c <= 'z'; c++) {
            String s = String.valueOf(c);
            if (!used.contains(s)) singles.add(s);
        }
        if (count <= singles.size()) {
            return new ArrayList<>(singles.subList(0, count));
        }
        List<String> result = new ArrayList<>();
        for (char a = 'a'; a <= 'z' && result.size() < count; a++) {
            for (char b = 'a'; b <= 'z' && result.size() < count; b++) {
                String s = "" + a + b;
                if (!used.contains(s) && !KEYWORDS.contains(s)) result.add(s);
            }
        }
        if (result.size() < count) {
            throw new IllegalStateException("Слишком много идентификаторов для двухбуквенных имён");
        }
        return result;
    }

    /** Склеивает лексемы, оставляя пробел только там, где без него код сломается */
    static String emit(List<Token> tokens) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (i > 0) {
                char a = sb.charAt(sb.length() - 1);
                char b = t.text.charAt(0);
                if (needsSpace(a, b)) sb.append(' ');
            }
            sb.append(t.text);
        }
        return sb.toString();
    }

    /** Нужен ли пробел между двумя соседними символами */
    static boolean needsSpace(char a, char b) {
        boolean wordA = isIdentPart(a);
        boolean wordB = isIdentPart(b);
        boolean opA = OP_CHARS.indexOf(a) >= 0;
        boolean opB = OP_CHARS.indexOf(b) >= 0;
        return (wordA && wordB) || (opA && opB);
    }

    static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$';
    }

    static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}