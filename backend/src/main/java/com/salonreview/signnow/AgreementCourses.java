package com.salonreview.signnow;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * Academy courses offered in the agreement form, names and list prices as on the Academy site
 * (pmu-annakara-home {@code lib/academy.ts}, 2026-12-01). The price is only a default: staff can
 * change it in the form.
 */
public final class AgreementCourses {

    public record Course(String name, BigDecimal price) {
    }

    private static Course course(String name, int price) {
        return new Course(name, BigDecimal.valueOf(price));
    }

    public static final List<Course> ALL = List.of(
            course("Brows Basic Course (Shading, Ombre)", 2470),
            course("Lips Basic Course (Lip Blush, Full Lips)", 2470),
            course("Eyes Basic Course (Lash Enhancement, Classic Eyeliner)", 2470),
            course("Nano Brows: Machine Hairstrokes Basic Course", 2470),
            course("Nano Brows: Advanced", 2470),
            course("Lash Enhancement, Classic Eyeliner, Eyeshadow", 2000),
            course("Advanced Luxury Lip Blush Tattoo", 1500),
            course("Areola Tattoo", 2000),
            course("Paramedical Tattoo Workshop", 2470),
            course("BB Glow", 399));

    public static Optional<Course> byName(String name) {
        return ALL.stream().filter(c -> c.name().equals(name)).findFirst();
    }

    private AgreementCourses() {
    }
}
