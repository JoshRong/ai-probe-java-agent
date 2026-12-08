package com.example.aiprobe.agent;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 方法入口使用的 EL 子集。整个表达式在加载规则时解析。 */
final class LogCondition {
    private static final Pattern TOKEN = Pattern.compile(
            "\\s*(?:('(?:[^'\\\\]|\\\\['\\\\])*')|(-?[0-9]+(?:\\.[0-9]+)?)"
                    + "|([A-Za-z_$][A-Za-z0-9_$]*)|(&&|\\|\\||==|!=|>=|<=|[!><.():\\[\\]]))");

    interface Expression {
        Object read(Class<?> owner, Object[] args) throws ReflectiveOperationException;
    }

    private final Matcher tokens;
    private final Map<String, LogFunction> functions;
    private String token;

    private LogCondition(String source, Map<String, LogFunction> functions) {
        this.tokens = TOKEN.matcher(source.trim());
        this.functions = functions;
        advance();
    }

    static Expression parse(String source, Map<String, LogFunction> functions) {
        if (source.length() > 512 || source.trim().isEmpty()) {
            throw new IllegalArgumentException("condition must contain 1 to 512 characters");
        }
        LogCondition parser = new LogCondition(source, functions);
        Expression condition = parser.or();
        if (parser.token != null) {
            throw invalid();
        }
        return condition;
    }

    private Expression or() {
        Expression result = and();
        while (take("||")) {
            Expression left = result;
            Expression right = and();
            result = (owner, args) -> bool(left.read(owner, args)) || bool(right.read(owner, args));
        }
        return result;
    }

    private Expression and() {
        Expression result = comparison();
        while (take("&&")) {
            Expression left = result;
            Expression right = comparison();
            result = (owner, args) -> bool(left.read(owner, args)) && bool(right.read(owner, args));
        }
        return result;
    }

    private Expression comparison() {
        Expression left = unary();
        String operator = token;
        if (operator == null || !operator.matches("==|!=|>=|<=|>|<")) {
            return left;
        }
        advance();
        Expression right = unary();
        return (owner, args) -> compare(operator, left.read(owner, args), right.read(owner, args));
    }

    private Expression unary() {
        if (take("!")) {
            Expression operand = unary();
            return (owner, args) -> !bool(operand.read(owner, args));
        }
        if (take("(")) {
            Expression nested = or();
            expect(")");
            return nested;
        }
        if (take("args")) {
            expect("[");
            String indexToken = next();
            if (!indexToken.matches("[0-9]+")) {
                throw invalid();
            }
            int index = Integer.parseInt(indexToken);
            expect("]");
            Expression result = (owner, args) -> args[index];
            while (take(".")) {
                String name = identifier();
                Expression parent = result;
                result = (owner, args) -> field(parent.read(owner, args), name);
            }
            return result;
        }
        String value = next();
        switch (value) {
            case "true":
                return (owner, args) -> Boolean.TRUE;
            case "false":
                return (owner, args) -> Boolean.FALSE;
            case "null":
                return (owner, args) -> null;
            default:
                if (value.startsWith("'")) {
                    String literal = value.substring(1, value.length() - 1).replaceAll("\\\\(['\\\\])", "$1");
                    return (owner, args) -> literal;
                }
                if (value.matches("-?[0-9]+(?:\\.[0-9]+)?")) {
                    BigDecimal number = new BigDecimal(value);
                    return (owner, args) -> number;
                }
                expect(":");
                String alias = value + ":" + identifier();
                expect("(");
                expect(")");
                LogFunction function = functions.get(alias);
                if (function == null) {
                    throw new IllegalArgumentException("unknown condition function: " + alias);
                }
                return (owner, args) -> function.invoke(owner);
        }
    }

    static boolean bool(Object value) {
        if (!(value instanceof Boolean)) {
            throw new IllegalArgumentException("condition requires a boolean");
        }
        return (Boolean) value;
    }

    private static boolean compare(String op, Object left, Object right) {
        BigDecimal a = number(left);
        BigDecimal b = number(right);
        if ("==".equals(op) || "!=".equals(op)) {
            boolean equal = a != null && b != null ? a.compareTo(b) == 0
                    : left == right || left instanceof String && left.equals(right)
                    || left instanceof Boolean && left.equals(right)
                    || left instanceof Character && left.equals(right);
            return "==".equals(op) == equal;
        }
        if (a == null || b == null) {
            throw new IllegalArgumentException("ordered comparison requires numbers");
        }
        int order = a.compareTo(b);
        switch (op) {
            case ">": return order > 0;
            case "<": return order < 0;
            case ">=": return order >= 0;
            default: return order <= 0;
        }
    }

    private static BigDecimal number(Object value) {
        if (value == null) {
            return null;
        }
        Class<?> type = value.getClass();
        // 数值转换只接受已知类型，避免调用业务对象自定义的 toString。
        if (type == Byte.class || type == Short.class || type == Integer.class || type == Long.class
                || type == Float.class || type == Double.class || type == BigDecimal.class) {
            return new BigDecimal(value.toString());
        }
        return null;
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        if (target == null) {
            throw new IllegalArgumentException("null condition receiver");
        }
        for (Class<?> type = target.getClass(); type != null && type.getClassLoader() != null; type = type.getSuperclass()) {
            Field field;
            try {
                field = type.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                continue;
            }
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                break;
            }
            field.setAccessible(true);
            return field.get(target);
        }
        throw new NoSuchFieldException(name);
    }

    private String identifier() {
        String value = next();
        if (!value.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
            throw invalid();
        }
        return value;
    }

    private String next() {
        String value = token;
        if (value == null) {
            throw invalid();
        }
        advance();
        return value;
    }

    private boolean take(String expected) {
        if (!expected.equals(token)) {
            return false;
        }
        advance();
        return true;
    }

    private void expect(String expected) {
        if (!take(expected)) {
            throw invalid();
        }
    }

    private void advance() {
        if (tokens.regionStart() == tokens.regionEnd()) {
            token = null;
        } else {
            if (!tokens.lookingAt()) {
                throw invalid();
            }
            token = tokens.group().trim();
            tokens.region(tokens.end(), tokens.regionEnd());
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid log condition syntax");
    }
}
