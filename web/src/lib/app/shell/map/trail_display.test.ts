import {describe, expect, it} from "vitest";
import type {HistoryPoint} from "#lib/api/history/history_repository.ts";
import {createTrailSource, DETAIL_PIXELS, segmentCrosses, toleranceFor, type TrailBounds} from "./trail_display";

const VIEW: TrailBounds = [0, 0, 1, 1];

function point(index: number, longitude: number, latitude: number): HistoryPoint {
    return {
        timestamp: index * 1_000,
        latitude,
        longitude,
        location_accuracy: 5,
        bearing: 0,
        bearing_accuracy: null,
        battery: null,
        is_raw: false,
    };
}

const track = (coordinates: [number, number][]) => coordinates.map(([lng, lat], i) => point(i, lng, lat));

/** Every point, unclipped and unthinned, cut to [bounds]. */
const clipped = (points: HistoryPoint[], bounds: TrailBounds) =>
    createTrailSource(points).drawnFor({tolerance: 0, bounds});

describe("segmentCrosses", () => {
    it("counts a stretch with an end inside", () => {
        expect(segmentCrosses(VIEW, 0.5, 0.5, 5, 5)).toBe(true);
    });

    it("counts a stretch cutting straight through with both ends outside", () => {
        expect(segmentCrosses(VIEW, -1, 0.5, 2, 0.5)).toBe(true);
        expect(segmentCrosses(VIEW, 0.5, -1, 0.5, 2)).toBe(true);
        expect(segmentCrosses(VIEW, -1, -1, 2, 2)).toBe(true);
    });

    it("counts a stretch clipping a corner", () => {
        expect(segmentCrosses(VIEW, -0.1, 0.8, 0.3, 1.2)).toBe(true);
    });

    it("leaves out a stretch passing by a corner", () => {
        expect(segmentCrosses(VIEW, -0.5, 0.6, 0.6, 1.8)).toBe(false);
    });

    it("leaves out a stretch beyond one edge", () => {
        expect(segmentCrosses(VIEW, -2, -1, -1, 3)).toBe(false);
        expect(segmentCrosses(VIEW, 0.5, 1.5, 0.8, 2)).toBe(false);
    });
});

describe("clipping a trail to the view", () => {
    it("keeps a stretch that crosses the view without a point inside it", () => {
        const drawn = clipped(track([[-3, 0.5], [-2, 0.5], [2, 0.5], [3, 0.5]]), VIEW);

        expect(drawn.coordinates).toEqual([[-2, 0.5], [2, 0.5]]);
        expect(Array.from(drawn.breaks)).toEqual([0, 0]);
    });

    it("keeps the points just outside around a stretch inside", () => {
        const drawn = clipped(track([[-3, 0.5], [-1, 0.5], [0.5, 0.5], [2, 0.5], [3, 0.5]]), VIEW);

        expect(drawn.coordinates).toEqual([[-1, 0.5], [0.5, 0.5], [2, 0.5]]);
    });

    it("breaks the line where it leaves the view and comes back", () => {
        const drawn = clipped(track([[0.5, 0.5], [2, 0.5], [5, 5], [6, 6], [2, 0.6], [0.6, 0.6]]), VIEW);

        expect(drawn.coordinates).toEqual([[0.5, 0.5], [2, 0.5], [2, 0.6], [0.6, 0.6]]);
        expect(Array.from(drawn.breaks)).toEqual([0, 0, 1, 0]);
    });

    it("keeps a crossing stretch that spans two chunks", () => {
        // 64 points far west, then 64 far east: the one stretch across the view joins
        // the last point of the first chunk to the first point of the second.
        const coordinates: [number, number][] = [];
        for (let i = 0; i < 64; i++) coordinates.push([-50 - i * 0.01, 0.5]);
        for (let i = 0; i < 64; i++) coordinates.push([50 + i * 0.01, 0.5]);

        const drawn = clipped(track(coordinates), VIEW);

        expect(drawn.coordinates).toEqual([coordinates[63], coordinates[64]]);
        expect(Array.from(drawn.breaks)).toEqual([0, 0]);
    });

    it("draws nothing of a trail that stays off screen", () => {
        const drawn = clipped(track([[-3, 3], [-2, 3], [2, 3], [3, 3]]), VIEW);

        expect(drawn.coordinates).toEqual([]);
    });
});

describe("choosing the detail for a zoom", () => {
    it("measures a pixel the way mapbox does, with the world 512 pixels wide at zoom 0", () => {
        expect(toleranceFor(0, 0, 512)).toBeCloseTo(360, 1);
        expect(toleranceFor(3, 0, 512)).toBeCloseTo(360 / 8, 1);
    });

    it("keeps points that are a pixel apart, at every zoom", () => {
        for (let zoom = 8; zoom <= 16; zoom += 0.25) {
            const pixel = toleranceFor(zoom, 0);
            const points = track(Array.from({length: 50}, (_, i) => [i * pixel, (i % 2) * pixel]));

            const drawn = createTrailSource(points).drawnFor({
                tolerance: toleranceFor(zoom, 0, DETAIL_PIXELS),
                bounds: null,
            });

            expect(drawn.coordinates).toHaveLength(points.length);
        }
    });

    it("leaves out no point further than a pixel from a drawn one, however far the reader zoomed out", () => {
        // A dense, winding track, with each rung built from the one before it.
        const points = track(Array.from({length: 5_000}, (_, i) => [i * 2e-6, Math.sin(i / 40) * 1e-3]));
        const source = createTrailSource(points);

        for (let zoom = 19; zoom >= 9; zoom -= 0.5) {
            const pixel = toleranceFor(zoom, 0);
            const {coordinates, sources} = source.drawnFor({
                tolerance: toleranceFor(zoom, 0, DETAIL_PIXELS),
                bounds: null,
            });

            // Measured against the drawn point before it, the one it was left out for.
            let at = 0;
            let furthest = 0;
            points.forEach((p, i) => {
                while (at + 1 < sources.length && sources[at + 1] <= i) at++;
                const [lng, lat] = coordinates[at];
                furthest = Math.max(furthest, Math.hypot(lng - p.longitude, lat - p.latitude));
            });
            expect(furthest).toBeLessThanOrEqual(pixel);
        }
    });

    it("still thins what cannot be told apart", () => {
        const pixel = toleranceFor(12, 0);
        const points = track(Array.from({length: 1_000}, (_, i) => [i * pixel * 0.01, 0]));

        const drawn = createTrailSource(points).drawnFor({
            tolerance: toleranceFor(12, 0, DETAIL_PIXELS),
            bounds: null,
        });

        expect(drawn.coordinates.length).toBeLessThan(100);
    });
});
