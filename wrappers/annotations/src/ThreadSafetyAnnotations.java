package com.databricks.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marker annotations that describe thread-safety contracts. They have no effect at run time. Static
 * analysis tools can read them.
 *
 * <p>A <em>capability</em> is an object that gives exclusive access to some state while code runs
 * inside it, such as a lock or a single-threaded executor.
 *
 * <p>All annotations are nested in this class so that they share one source file.
 */
public final class ThreadSafetyAnnotations {
  private ThreadSafetyAnnotations() {}

  /** Marks a type whose instances are capabilities. */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target(ElementType.TYPE)
  public @interface Capability {}

  /**
   * Marks a function parameter that runs while it holds a capability. On a method parameter, the
   * capability is the receiver of the method unless {@link #value()} names another one.
   */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target({ElementType.PARAMETER, ElementType.METHOD})
  public @interface RunsInCapability {
    /**
     * The capability: the name of another parameter, or an expression relative to the enclosing
     * class. An empty string means the receiver of the method.
     */
    String value() default "";

    /**
     * True if the method runs the function on the calling thread before it returns. The function
     * then also holds the capabilities of the caller.
     */
    boolean synchronous() default false;
  }

  /**
   * Marks a function parameter that runs on the calling thread before the method returns. The
   * function holds the capabilities of the caller.
   */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target({ElementType.PARAMETER, ElementType.METHOD})
  public @interface RunsInCaller {}

  /**
   * Marks a method that fails at run time if the calling thread does not hold a capability. After
   * the call, analysis tools treat the code as holding the capability.
   */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target(ElementType.METHOD)
  public @interface AssertsCapability {
    /** The capability, as an expression. An empty string means the receiver of the method. */
    String value() default "";
  }

  /**
   * Marks a method that returns, or a field that holds, the same capability as another value. For
   * example, a view of an executor as a more general executor type.
   */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target({ElementType.METHOD, ElementType.FIELD})
  public @interface SameCapability {
    /**
     * The other value. On a method: the name of a parameter, or an empty string for the receiver.
     * On a field: an expression relative to the enclosing class.
     */
    String value() default "";
  }

  /**
   * Requires every type argument for the annotated type parameter to be immutable. Equivalent to
   * {@code com.google.errorprone.annotations.ImmutableTypeParameter}.
   */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target(ElementType.TYPE_PARAMETER)
  public @interface ImmutableTypeParameter {}
}
