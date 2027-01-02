package io.github.taskforcesh.bullmq.spring.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Injects the job payload into a {@code @BullWorker} or event handler method parameter.
 *
 * <p>A {@code String} parameter receives the raw JSON payload. Any other type is deserialized from
 * the JSON payload using Jackson (for example {@code Map<String, Object>} or a POJO).
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface JobData {}
