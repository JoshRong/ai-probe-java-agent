package com.example.aiprobe.agent;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Objects;
import java.util.regex.Pattern;

/** OAP 管理函数别名，业务 JVM 只接受部署时明确授权的静态方法。 */
final class LogFunction {
    private static final String IDENTIFIER = "[A-Za-z_$][A-Za-z0-9_$]*";
    static final Pattern ALIAS = Pattern.compile(IDENTIFIER + ":" + IDENTIFIER);
    private final String className;
    private final String methodName;
    private final ClassValue<Method> methods = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> owner) {
            try {
                Class<?> type = Class.forName(className, false, owner.getClassLoader());
                Method method = type.getDeclaredMethod(methodName);
                Class<?> result = method.getReturnType();
                if (!Modifier.isPublic(type.getModifiers()) || !Modifier.isPublic(method.getModifiers())
                        || !Modifier.isStatic(method.getModifiers()) || type.getClassLoader() == null
                        || !(result == String.class || result == Boolean.class || result == Long.class
                             || result == Integer.class || result == long.class || result == int.class
                             || result == boolean.class)) {
                    throw new IllegalArgumentException("condition function must be public static and return a scalar");
                }
                return method;
            } catch (ReflectiveOperationException ex) {
                throw new IllegalArgumentException("condition function cannot be resolved", ex);
            }
        }
    };

    LogFunction(String className, String methodName) {
        this.className = className;
        this.methodName = methodName;
        String target = className + "#" + methodName;
        if (!className.matches(IDENTIFIER + "(\\." + IDENTIFIER + ")+") || !methodName.matches(IDENTIFIER)
                || !Pattern.compile("\\s*,\\s*").splitAsStream(
                        System.getProperty("ai.probe.watch.allowedFunctions", "").trim()).anyMatch(target::equals)) {
            throw new IllegalArgumentException("condition function is not allowed: " + target);
        }
    }

    Object invoke(Class<?> owner) throws ReflectiveOperationException {
        return methods.get(owner).invoke(null);
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof LogFunction)) {
            return false;
        }
        LogFunction function = (LogFunction) other;
        return className.equals(function.className) && methodName.equals(function.methodName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(className, methodName);
    }
}
