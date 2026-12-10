package com.boresight;

import android.content.Context;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;

/**
 * Which way the phone is pointing, corrected to true north and smoothed.
 *
 * Both sky screens turn their chart to match where the phone is aimed, and both had
 * their own copy of this: pick the rotation vector sensor, build a rotation matrix,
 * take the azimuth, add the local declination, smooth it, hand it to the view. Forty
 * identical lines twice over.
 *
 * The copies had already drifted, which is the reason to merge them rather than merely
 * the excuse. The satellite screen asked only for {@code TYPE_ROTATION_VECTOR}; the GNSS
 * screen falls back to {@code TYPE_GEOMAGNETIC_ROTATION_VECTOR}, which is what a handset
 * without a gyroscope offers instead. On such a phone the satellite sky simply never
 * turned, silently, because {@code getDefaultSensor} returned null and the registration
 * was skipped. One implementation cannot drift from itself.
 *
 * Two details worth keeping in one place. The heading is smoothed on the unit circle
 * rather than in degrees, because averaging across the 359-to-0 wrap gives a number
 * pointing the opposite way. And satellite azimuths are against true north while the
 * sensor reports magnetic, so the declination for where you are standing is added
 * before anything is plotted — which needs a position, so until there is a fix the
 * correction is zero and the chart is out by the local declination.
 */
public final class Compass implements SensorEventListener {

    /** Told the smoothed true-north heading in degrees, and the sensor's own accuracy. */
    public interface Listener {
        void heading(float trueDeg, int accuracy);
    }

    /**
     * Smoothing weight per sample. Enough to stop the chart shivering while the phone
     * is held still, little enough that turning round does not lag behind the view.
     */
    private static final float SMOOTHING = 0.22f;

    private final SensorManager sm;
    private final Sensor rotation;

    private final float[] rotMatrix = new float[9];
    private final float[] orientation = new float[3];

    private float headingSin, headingCos;
    private boolean seeded;
    private float smoothed;
    private float declination;          // magnetic to true, degrees east
    private int accuracy = -1;

    private Listener listener;

    public Compass(Context c) {
        sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
        Sensor s = null;
        if (sm != null) {
            s = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            // No gyroscope: the magnetometer-only rotation vector is the fallback, and
            // is all some handsets have.
            if (s == null) s = sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
        }
        rotation = s;
    }

    /** False when the phone reports no usable rotation sensor at all. */
    public boolean available() { return sm != null && rotation != null; }

    public void start(Listener l) {
        listener = l;
        if (!available()) return;
        sm.registerListener(this, rotation, SensorManager.SENSOR_DELAY_UI);
    }

    public void stop() {
        listener = null;
        if (sm != null) {
            try { sm.unregisterListener(this); } catch (Throwable ignored) { }
        }
    }

    /**
     * Give it a position, so magnetic north can be corrected to true north.
     *
     * Safe to call on every fix. Without one the declination stays at zero, which in
     * Colorado is about eight degrees of error — visible on a sky chart, and worth
     * knowing is there rather than wondering why the plot is rotated.
     */
    public void setPosition(Location l) {
        if (l == null) return;
        try {
            GeomagneticField gf = new GeomagneticField((float) l.getLatitude(),
                    (float) l.getLongitude(), (float) l.getAltitude(), l.getTime());
            declination = gf.getDeclination();
        } catch (Throwable ignored) { }
    }

    public float declination() { return declination; }
    public float heading() { return smoothed; }
    public int accuracy() { return accuracy; }

    /** The caveat to print beside a heading, or an empty string when there is none. */
    public String accuracyNote() {
        if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) return "   unreliable";
        if (accuracy == SensorManager.SENSOR_STATUS_ACCURACY_LOW) return "   low accuracy";
        return "";
    }

    @Override public void onSensorChanged(SensorEvent e) {
        int type = e.sensor.getType();
        if (type != Sensor.TYPE_ROTATION_VECTOR
                && type != Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) return;

        SensorManager.getRotationMatrixFromVector(rotMatrix, e.values);
        SensorManager.getOrientation(rotMatrix, orientation);

        // Azimuth of the top of the phone, held flat, against magnetic north.
        float trueHeading = (float) Math.toDegrees(orientation[0]) + declination;

        double rad = Math.toRadians(trueHeading);
        float sin = (float) Math.sin(rad), cos = (float) Math.cos(rad);
        if (!seeded) {
            headingSin = sin; headingCos = cos; seeded = true;
        } else {
            headingSin += (sin - headingSin) * SMOOTHING;
            headingCos += (cos - headingCos) * SMOOTHING;
        }
        smoothed = (float) ((Math.toDegrees(Math.atan2(headingSin, headingCos)) + 360) % 360);

        Listener l = listener;
        if (l != null) l.heading(smoothed, accuracy);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int acc) {
        int type = sensor.getType();
        if (type == Sensor.TYPE_ROTATION_VECTOR
                || type == Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR
                || type == Sensor.TYPE_MAGNETIC_FIELD) {
            accuracy = acc;
        }
    }
}
