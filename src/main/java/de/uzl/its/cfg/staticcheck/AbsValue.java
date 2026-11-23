package de.uzl.its.cfg.staticcheck;

import java.util.Objects;
import org.objectweb.asm.tree.analysis.Value;

/**
 * Abstract value of a local variable or operand stack slot for {@link ExceptionFreedomCheck}.
 *
 * <p>Every fact is an over-approximation of the concrete values the slot can hold: {@code BOTTOM}
 * holds none (not reached yet), {@code NULL} only null, {@code NONNULL} only references, {@code REF}
 * references or null, {@code PRIM} a primitive and {@code UNKNOWN} anything. The optional facts
 * narrow this further and are dropped (set to null) whenever two values with different facts meet.
 *
 * <p>An int-sized primitive ({@code PRIM}, size 1) also has a range {@code [lo, hi]} that holds
 * every value it may take as a Java int (a float in such a slot has the full range, and nothing
 * reads a range of a float); {@code constant} is set exactly when the range is a single value. A
 * non-null array has a minimum length. Ranges join to their hull ({@link #join}); at loop heads
 * {@link RangeFrame} widens them to the method's own constants, so that the analysis ends.
 */
final class AbsValue implements Value {

    enum Kind {
        BOTTOM,
        PRIM,
        NULL,
        NONNULL,
        REF,
        UNKNOWN
    }

    static final long INT_MIN = Integer.MIN_VALUE;
    static final long INT_MAX = Integer.MAX_VALUE;

    final Kind kind;
    final int size;
    /** PRIM: the int or long value, if it is a known constant. */
    final Long constant;
    /** NONNULL array: its length, if it is a known constant. */
    final Integer length;
    /**
     * NONNULL array: its length equals the number of constants of this enum class. PRIM: the value
     * is that number.
     */
    final String lengthOf;
    /** PRIM: the value is the ordinal of a constant of this enum class (0 <= v < its constant count). */
    final String ordinalOf;
    /** NONNULL: the runtime class of the object (internal name, or descriptor for arrays). */
    final String exactType;
    /** NULL/NONNULL/REF: a type every non-null value is an instance of. */
    final String staticType;
    /** The receiver of the current instance method, unchanged since method entry. */
    final boolean isThis;
    /** The slot may hold the receiver of the current instance method (a may-alias fact, kept by joins). */
    final boolean mayBeThis;
    /**
     * The exception caught by the handler with this index in the method's try-catch list (-1: not a
     * caught exception, or not known to be one).
     */
    final int caughtBy;
    /** PRIM of size 1: every value lies in {@code [lo, hi]} (as an int). Other kinds: the int range. */
    final long lo, hi;
    /** NONNULL array: its length is at least this. */
    final int minLength;
    /**
     * A value on the operand stack: the local it was loaded from (ILOAD), whose value it still is
     * ({@link RangeFrame} drops it when the local is written); -1 if none. A comparison of it refines
     * that local on each side of the branch.
     */
    final int fromLocal;

    static final AbsValue UNKNOWN1 = new AbsValue(Kind.UNKNOWN, 1, null, null, null, null, null, null, false);
    static final AbsValue PRIM1 = prim(1);
    static final AbsValue PRIM2 = prim(2);
    static final AbsValue NULL = new AbsValue(Kind.NULL, 1, null, null, null, null, null, null, false);

    AbsValue(Kind kind, int size, Long constant, Integer length, String lengthOf, String ordinalOf,
             String exactType, String staticType, boolean isThis) {
        this(kind, size, constant, length, lengthOf, ordinalOf, exactType, staticType, isThis, -1);
    }

    AbsValue(Kind kind, int size, Long constant, Integer length, String lengthOf, String ordinalOf,
             String exactType, String staticType, boolean isThis, int caughtBy) {
        this(kind, size, constant, length, lengthOf, ordinalOf, exactType, staticType, isThis, caughtBy, isThis,
                kind == Kind.PRIM && size == 1 && constant != null ? constant : INT_MIN,
                kind == Kind.PRIM && size == 1 && constant != null ? constant : INT_MAX,
                length != null ? length : 0, -1);
    }

    private AbsValue(Kind kind, int size, Long constant, Integer length, String lengthOf, String ordinalOf,
                     String exactType, String staticType, boolean isThis, int caughtBy, boolean mayBeThis,
                     long lo, long hi, int minLength, int fromLocal) {
        this.mayBeThis = mayBeThis || isThis;
        this.kind = kind;
        this.size = size;
        boolean ranged = kind == Kind.PRIM && size == 1;
        this.lo = ranged ? Math.max(INT_MIN, lo) : INT_MIN;
        this.hi = ranged ? Math.min(INT_MAX, hi) : INT_MAX;
        this.constant = ranged ? (this.lo == this.hi ? Long.valueOf(this.lo) : null) : constant;
        this.length = length;
        this.minLength = kind == Kind.NONNULL ? Math.max(minLength, length != null ? length : 0) : 0;
        this.lengthOf = lengthOf;
        this.ordinalOf = ordinalOf;
        this.exactType = exactType;
        this.staticType = staticType;
        this.isThis = isThis;
        this.caughtBy = caughtBy;
        this.fromLocal = fromLocal;
    }

    private AbsValue with(long lo, long hi, int minLength, int fromLocal) {
        return new AbsValue(kind, size, constant, length, lengthOf, ordinalOf, exactType, staticType, isThis,
                caughtBy, mayBeThis, lo, hi, minLength, fromLocal);
    }

    static AbsValue prim(int size) {
        return new AbsValue(Kind.PRIM, size, null, null, null, null, null, null, false);
    }

    static AbsValue constant(int size, long value) {
        return new AbsValue(Kind.PRIM, size, value, null, null, null, null, null, false);
    }

    /** An int in {@code [lo, hi]} (clamped to the int range; the full range if lo > hi). */
    static AbsValue range(long lo, long hi) {
        if (lo > hi) return PRIM1;
        return PRIM1.with(lo, hi, 0, -1);
    }

    static AbsValue bottom(int size) {
        return new AbsValue(Kind.BOTTOM, size, null, null, null, null, null, null, false);
    }

    static AbsValue ref(String staticType) {
        return new AbsValue(Kind.REF, 1, null, null, null, null, null, staticType, false);
    }

    static AbsValue nonNull(String staticType) {
        return new AbsValue(Kind.NONNULL, 1, null, null, null, null, null, staticType, false);
    }

    /** A non-null object whose runtime class is known (a fresh allocation, a String literal, ...). */
    static AbsValue exact(String type) {
        return new AbsValue(Kind.NONNULL, 1, null, null, null, null, type, type, false);
    }

    static AbsValue array(String type, Integer length, String lengthOf) {
        return new AbsValue(Kind.NONNULL, 1, null, length, lengthOf, null, type, type, false);
    }

    /** A fresh array whose length is known to be at least {@code minLength}. */
    static AbsValue array(String type, Integer length, int minLength, String lengthOf) {
        return array(type, length, lengthOf).with(INT_MIN, INT_MAX, minLength, -1);
    }

    AbsValue withThis() {
        return new AbsValue(kind, size, constant, length, lengthOf, ordinalOf, exactType, staticType, true,
                caughtBy, true, lo, hi, minLength, fromLocal);
    }

    static AbsValue caught(String type, int handler) {
        return new AbsValue(Kind.NONNULL, 1, null, null, null, null, null, type, false, handler);
    }

    /** The same value without the facts that only hold where it was computed (receiver, handler, local). */
    AbsValue escaped() {
        if (!mayBeThis && caughtBy < 0 && fromLocal < 0) return this;
        return new AbsValue(kind, size, constant, length, lengthOf, ordinalOf, exactType, staticType, false, -1,
                false, lo, hi, minLength, -1);
    }

    AbsValue withOrdinalOf(String enumType) {
        return new AbsValue(kind, size, constant, length, lengthOf, enumType, exactType, staticType, isThis, caughtBy,
                mayBeThis, lo, hi, minLength, fromLocal);
    }

    AbsValue withLengthOf(String enumType) {
        return new AbsValue(kind, size, constant, length, enumType, ordinalOf, exactType, staticType, isThis, caughtBy,
                mayBeThis, lo, hi, minLength, fromLocal);
    }

    /** The value as loaded from local {@code local} (see {@link #fromLocal}), or with none for -1. */
    AbsValue withFromLocal(int local) {
        return fromLocal == local ? this : with(lo, hi, minLength, local);
    }

    /** The same value restricted to {@code [lo, hi]}, if it is an int; unchanged if that is empty. */
    AbsValue restrict(long lo, long hi) {
        if (!isInt()) return this;
        long l = Math.max(this.lo, lo), h = Math.min(this.hi, hi);
        if (l > h) return this;
        return with(l, h, minLength, fromLocal);
    }

    /** An int-sized primitive, whose range applies. */
    boolean isInt() {
        return kind == Kind.PRIM && size == 1;
    }

    boolean isBottom() {
        return kind == Kind.BOTTOM;
    }

    boolean isNull() {
        return kind == Kind.NULL;
    }

    /** No concrete value of this slot can be null (BOTTOM holds no value at all). */
    boolean isNonNull() {
        return kind == Kind.NONNULL || kind == Kind.BOTTOM;
    }

    boolean isReference() {
        return kind == Kind.NULL || kind == Kind.NONNULL || kind == Kind.REF;
    }

    @Override
    public int getSize() {
        return size;
    }

    /** The least upper bound of two values. */
    static AbsValue join(AbsValue a, AbsValue b) {
        AbsValue j = joinFacts(a, b);
        if ((a.mayBeThis || b.mayBeThis) && !j.mayBeThis) {
            j = new AbsValue(j.kind, j.size, j.constant, j.length, j.lengthOf, j.ordinalOf, j.exactType, j.staticType,
                    j.isThis, j.caughtBy, true, j.lo, j.hi, j.minLength, j.fromLocal);
        }
        return j;
    }

    private static AbsValue joinFacts(AbsValue a, AbsValue b) {
        if (a.equals(b)) return a;
        if (a.isBottom()) return b;
        if (b.isBottom()) return a;
        if (a.size != b.size) return UNKNOWN1;
        int from = a.fromLocal == b.fromLocal ? a.fromLocal : -1;
        if (a.kind == Kind.PRIM && b.kind == Kind.PRIM) {
            return new AbsValue(Kind.PRIM, a.size, same(a.constant, b.constant), null,
                    same(a.lengthOf, b.lengthOf), same(a.ordinalOf, b.ordinalOf), null, null, false, -1, false,
                    Math.min(a.lo, b.lo), Math.max(a.hi, b.hi), 0, from);
        }
        if (a.isReference() && b.isReference()) {
            boolean thisRef = a.isThis && b.isThis;
            if (a.kind == Kind.NULL || b.kind == Kind.NULL) {
                AbsValue other = a.kind == Kind.NULL ? b : a;
                return new AbsValue(other.kind == Kind.NULL ? Kind.NULL : Kind.REF, 1, null, null, null, null,
                        null, other.staticType, false);
            }
            if (a.kind == Kind.NONNULL && b.kind == Kind.NONNULL) {
                return new AbsValue(Kind.NONNULL, 1, null, same(a.length, b.length), same(a.lengthOf, b.lengthOf),
                        null, same(a.exactType, b.exactType), same(a.staticType, b.staticType), thisRef,
                        a.caughtBy == b.caughtBy ? a.caughtBy : -1, thisRef, INT_MIN, INT_MAX,
                        Math.min(a.minLength, b.minLength), -1);
            }
            return new AbsValue(Kind.REF, 1, null, null, null, null, null, same(a.staticType, b.staticType), false);
        }
        return a.size == 1 ? UNKNOWN1 : new AbsValue(Kind.UNKNOWN, a.size, null, null, null, null, null, null, false);
    }

    /**
     * The join of {@code old} and {@code joined} (their join) widened: a bound of an int that grew
     * moves out to the next of {@code thresholds} (sorted ascending), or to the end of the int
     * range; a minimum array length that shrank drops to 0. The thresholds are finitely many, so a
     * value can be widened only finitely often.
     */
    static AbsValue widen(AbsValue old, AbsValue joined, long[] thresholds) {
        if (old == null || !joined.isInt() || !old.isInt()) {
            if (old != null && joined.kind == Kind.NONNULL && old.kind == Kind.NONNULL && joined.minLength < old.minLength) {
                return joined.with(joined.lo, joined.hi, 0, joined.fromLocal);
            }
            return joined;
        }
        long l = joined.lo, h = joined.hi;
        if (l < old.lo) {
            long w = INT_MIN;
            for (long t : thresholds) if (t <= l) w = t;
            l = w;
        }
        if (h > old.hi) {
            long w = INT_MAX;
            for (int i = thresholds.length - 1; i >= 0; i--) if (thresholds[i] >= h) w = thresholds[i];
            h = w;
        }
        return l == joined.lo && h == joined.hi ? joined : joined.with(l, h, joined.minLength, joined.fromLocal);
    }

    /**
     * For facts joined across methods (parameters, returns, fields): a bound that grows goes to the
     * end of the int range, so that the fixpoint over the program ends.
     */
    static AbsValue widenAcrossMethods(AbsValue old, AbsValue joined) {
        return widen(old, joined, new long[0]);
    }

    private static <T> T same(T a, T b) {
        return Objects.equals(a, b) ? a : null;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AbsValue)) return false;
        AbsValue v = (AbsValue) o;
        return kind == v.kind && size == v.size && isThis == v.isThis && mayBeThis == v.mayBeThis && caughtBy == v.caughtBy
                && lo == v.lo && hi == v.hi && minLength == v.minLength && fromLocal == v.fromLocal
                && Objects.equals(constant, v.constant)
                && Objects.equals(length, v.length) && Objects.equals(lengthOf, v.lengthOf)
                && Objects.equals(ordinalOf, v.ordinalOf) && Objects.equals(exactType, v.exactType)
                && Objects.equals(staticType, v.staticType);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, size, constant, length, lengthOf, ordinalOf, exactType, staticType, isThis, mayBeThis,
                caughtBy, lo, hi, minLength, fromLocal);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(kind.name());
        if (constant != null) sb.append('=').append(constant);
        else if (isInt() && (lo != INT_MIN || hi != INT_MAX)) sb.append(" [").append(lo).append(", ").append(hi).append(']');
        if (length != null) sb.append(" len=").append(length);
        else if (minLength > 0) sb.append(" len>=").append(minLength);
        if (lengthOf != null) sb.append(" lenOf=").append(lengthOf);
        if (ordinalOf != null) sb.append(" ordOf=").append(ordinalOf);
        if (exactType != null) sb.append(" exact=").append(exactType);
        else if (staticType != null) sb.append(" type=").append(staticType);
        if (isThis) sb.append(" this");
        else if (mayBeThis) sb.append(" maybe-this");
        if (caughtBy >= 0) sb.append(" caught#").append(caughtBy);
        if (fromLocal >= 0) sb.append(" from#").append(fromLocal);
        return sb.toString();
    }
}
