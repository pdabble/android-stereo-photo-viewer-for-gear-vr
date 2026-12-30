package com.stereoviewer;

import android.graphics.Bitmap;
import android.graphics.Rect;

/** A decoded picture. Both eyes may point into the same bitmap. */
final class StereoPhoto {
    final Bitmap left, right;
    final Rect leftSrc, rightSrc;
    /** Display width / height of one eye, after undoing any squeeze. */
    final float aspect;
    final String kind;
    /** Near, middle and far shift between the eyes, or null for 2D and unclear pictures. */
    float[] depthRange;
    /** Angles in radians if the picture surrounds the viewer: width, height, latitude of its centre. */
    float[] surround;

    StereoPhoto(Bitmap left, Rect leftSrc, Bitmap right, Rect rightSrc, float aspect, String kind) {
        this.left = left;
        this.leftSrc = leftSrc;
        this.right = right;
        this.rightSrc = rightSrc;
        this.aspect = aspect;
        this.kind = kind;
    }

    /**
     * How far to slide the eyes together, as a fraction of the picture width. Some cameras store
     * both views far apart, and then distant things would force the eyes to turn outwards.
     * @param farLimit where the background may end up: 0 is as deep as the screen itself
     */
    float comfortShift(boolean swapped, float farLimit) {
        if (depthRange == null) return 0;
        float middle = swapped ? -depthRange[1] : depthRange[1];
        float far = swapped ? -depthRange[0] : depthRange[2];
        final float nearLimit = -0.05f;
        if (far > farLimit) return far - farLimit;
        // Everything too close: push it back, but only as far as the background allows.
        if (middle < nearLimit) return -Math.min(nearLimit - middle, farLimit - far);
        return 0;
    }
}
