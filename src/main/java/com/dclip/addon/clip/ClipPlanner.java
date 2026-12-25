package com.dclip.addon.clip;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoublePredicate;

/**
 * Pure-Java planning logic for vertical clipping. No Minecraft types are referenced here.
 */
public final class ClipPlanner {
    private ClipPlanner() {
    }

    public enum Profile {
        /** Accepted by every server, including vanilla: 10 * sqrt(5) blocks. */
        UNIVERSAL,
        /** Paper 26.4+ credits at most 5 packets to a single move: 50 blocks on foot, 100 riding a vehicle. */
        CRAFTBUKKIT,
        /** Paper up to 26.3 credits up to 20 packets: 200 blocks. */
        CRAFTBUKKIT_LEGACY
    }

    /** Longest single hop in blocks. */
    public static double maxHop(Profile profile, boolean vehicle) {
        return switch (profile) {
            case CRAFTBUKKIT_LEGACY -> 180.0;
            case CRAFTBUKKIT -> vehicle ? 99.0 : 49.5;
            case UNIVERSAL -> vehicle ? 9.9 : 22.3;
        };
    }

    /** Total move packets (fillers + the one position packet) to send in one burst for a hop. Always >= 1. */
    public static int packetsFor(Profile profile, boolean vehicle, double distance) {
        if (profile == Profile.UNIVERSAL) {
            if (vehicle) {
                return 1;
            }
            return universalPlayerPackets(distance);
        }

        if (profile == Profile.CRAFTBUKKIT && vehicle) {
            if (distance <= 9.9) {
                return 1;
            }
            int packets = (int) Math.ceil(Math.min(distance, 100.0) / 20.0) + 1;
            return Math.max(1, Math.min(6, packets));
        }

        if (distance <= 9.9) {
            return 1;
        }
        if (distance <= 22.3) {
            return universalPlayerPackets(distance);
        }
        int packets = (int) Math.ceil(distance / 10.0) + 1;
        return Math.min(19, packets);
    }

    private static int universalPlayerPackets(double distance) {
        int packets = (int) Math.ceil((distance * distance) / 100.0);
        return Math.max(1, Math.min(5, packets));
    }

    /**
     * Y positions to visit in order, excluding startY, ending exactly with targetY; null if no route.
     * fits.test(y) = body fits with feet at y.
     */
    public static double[] planRoute(double startY, double targetY, double maxHop, DoublePredicate fits) {
        double delta = targetY - startY;
        if (Math.abs(delta) <= maxHop) {
            // The caller already validated the target position.
            return new double[] {targetY};
        }
        if (!(maxHop > 0.0) || !Double.isFinite(startY) || !Double.isFinite(targetY) || !Double.isFinite(maxHop)) {
            return null;
        }

        List<Double> route = new ArrayList<>();
        // Candidates are always multiples of 1/16, so the grid index uniquely identifies y.
        Map<Long, Boolean> fitsCache = new HashMap<>();
        double y = startY;

        while (true) {
            double remaining = targetY - y;
            if (Math.abs(remaining) <= maxHop) {
                route.add(targetY);
                return toArray(route);
            }

            double next = Double.NaN;

            if (remaining > 0.0) {
                // Largest grid index whose y is <= y + maxHop (the epsilon only guards the floor).
                long nMax = (long) Math.floor((y + maxHop) * 16.0 + 1e-9);
                // Smallest grid index whose y is strictly greater than y.
                long nMin = (long) Math.floor(y * 16.0) + 1;

                for (long n = nMax; n >= nMin; n--) {
                    double candidate = n / 16.0;
                    if (candidate >= targetY) {
                        continue; // Never overshoot the target and never test the target.
                    }
                    if (candidate - y > maxHop) {
                        continue;
                    }
                    if (fitsCached(n, candidate, fits, fitsCache)) {
                        next = candidate;
                        break;
                    }
                }
            } else {
                // Smallest grid index whose y is >= y - maxHop.
                long nMin = (long) Math.ceil((y - maxHop) * 16.0 - 1e-9);
                // Largest grid index whose y is strictly less than y.
                long nMax = (long) Math.ceil(y * 16.0) - 1;

                for (long n = nMin; n <= nMax; n++) {
                    double candidate = n / 16.0;
                    if (candidate <= targetY) {
                        continue; // Never overshoot the target and never test the target.
                    }
                    if (y - candidate > maxHop) {
                        continue;
                    }
                    if (fitsCached(n, candidate, fits, fitsCache)) {
                        next = candidate;
                        break;
                    }
                }
            }

            if (Double.isNaN(next)) {
                return null;
            }

            route.add(next);
            y = next;
        }
    }

    private static boolean fitsCached(long gridIndex, double y, DoublePredicate fits, Map<Long, Boolean> cache) {
        Boolean cached = cache.get(gridIndex);
        if (cached != null) {
            return cached;
        }
        boolean result = fits.test(y);
        cache.put(gridIndex, result);
        return result;
    }

    private static double[] toArray(List<Double> route) {
        double[] result = new double[route.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = route.get(i);
        }
        return result;
    }
}
