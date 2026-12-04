package graalgo.test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * The interface-freeze check (GG-0020): each frozen signature exists with the exact parameter
 * types and return type and the public/static shape, each frozen class and constructor is
 * public. Used by the freeze tests of the shared runtime and of v1.
 */
public final class FrozenSignatures {
    private FrozenSignatures() {}

    /** A frozen method; static unless {@code wantStatic} is false. */
    public record Sig(String cls, String name, Class<?>[] params, Class<?> ret, boolean wantStatic) {
        public Sig(String cls, String name, Class<?>[] params, Class<?> ret) {
            this(cls, name, params, ret, true);
        }
    }

    /** A frozen public constructor. */
    public record Ctor(String cls, Class<?>[] params) {}

    /** Resolves a class of a frozen list; unchecked so static blocks compile. */
    public static Class<?> cl(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("frozen referenced class missing: " + name, e);
        }
    }

    /** One line per frozen item that is missing or changed shape. */
    public static List<String> missing(List<Sig> sigs, List<String> classes, List<Ctor> ctors) {
        List<String> missing = new ArrayList<>();
        for (Sig s : sigs) {
            try {
                Class<?> cls = Class.forName(s.cls());
                Method m = cls.getMethod(s.name(), s.params());
                boolean isStatic = Modifier.isStatic(m.getModifiers());
                boolean shapeOk = Modifier.isPublic(m.getModifiers())
                        && (s.wantStatic() == isStatic)
                        && m.getReturnType().equals(s.ret());
                if (!shapeOk) {
                    missing.add(s.cls() + "#" + s.name()
                        + " (expected " + (s.wantStatic() ? "public static" : "public instance")
                        + " returning " + s.ret().getSimpleName()
                        + ", found " + (isStatic ? "static" : "instance")
                        + " returning " + m.getReturnType().getSimpleName() + ")");
                }
            } catch (ClassNotFoundException | NoSuchMethodException e) {
                missing.add(s.cls() + "#" + s.name() + " (" + e.getMessage() + ")");
            }
        }
        for (String cn : classes) {
            try {
                Class<?> cls = Class.forName(cn);
                if (!Modifier.isPublic(cls.getModifiers())) {
                    missing.add(cn + " (not public)");
                }
            } catch (ClassNotFoundException e) {
                missing.add(cn + " (class missing)");
            }
        }
        for (Ctor c : ctors) {
            try {
                Class<?> cls = Class.forName(c.cls());
                Constructor<?> k = cls.getConstructor(c.params());
                if (!Modifier.isPublic(k.getModifiers())) {
                    missing.add(c.cls() + "#<init> (not public)");
                }
            } catch (ClassNotFoundException | NoSuchMethodException e) {
                missing.add(c.cls() + "#<init> (" + e.getMessage() + ")");
            }
        }
        return missing;
    }
}
