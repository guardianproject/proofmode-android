package org.witness.proofmode.util;


import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import androidx.core.app.ActivityCompat;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import timber.log.Timber;

public final class GPSTracker implements LocationListener {

    private final Context mContext;

    // flag for GPS status
    public boolean isGPSEnabled = false;

    // flag for network status
    boolean isNetworkEnabled = false;

    // flag for GPS status
    boolean canGetLocation = false;

    Location currentBestLocation; // location

    // Newest fix from GPS_PROVIDER specifically. Kept apart from currentBestLocation,
    // which may be a network fix: only a GNSS fix's getTime() is satellite UTC rather
    // than a copy of the device clock.
    // volatile: written on the listener's looper, read from signing threads.
    private volatile Location lastGpsFix;
    double latitude; // latitude
    double longitude; // longitude

    // Minimum interval and displacement for location updates. No displacement: a user
    // standing still must keep getting fixes, or their location would look out of date.
    private static final long MIN_TIME_BW_UPDATES_MS = 10_000;
    private static final float MIN_DISTANCE_CHANGE_FOR_UPDATES_M = 0f;

    private static final int STALENESS_LIMIT = 1000 * 60 * 1;

    // Whoever currently needs updates (camera screen, running imports). Guarded by this.
    private final Set<Object> mUpdateOwners = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean mSubscribed = false;

    // Declaring a Location Manager
    protected LocationManager locationManager;

    public GPSTracker(Context context) {
        mContext = context;

        locationManager = (LocationManager) mContext
                .getSystemService(Context.LOCATION_SERVICE);

        getLocation();

    }

    /**
     * Subscribe to location updates on behalf of owner, until a matching
     * {@link #stopUpdates}. The provider subscription is shared, and is dropped when
     * the last owner stops. Idempotent per owner; calling again re-reads permissions
     * and provider state, so a newly granted permission takes effect.
     *
     * Callable from any thread: callbacks are always delivered on the main looper.
     */
    public synchronized void startUpdates(Object owner) {
        mUpdateOwners.add(owner);
        subscribe();
    }

    /** End owner's interest in updates. Fixes already received stay available. */
    public synchronized void stopUpdates(Object owner) {
        if (mUpdateOwners.remove(owner) && mUpdateOwners.isEmpty()) {
            Timber.d("disabling location listener updates");
            mSubscribed = false;
            locationManager.removeUpdates(this);
        }
    }

    /** True while subscribed and at least one location provider is switched on. */
    public synchronized boolean isUpdating() {
        return mSubscribed
                && (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
    }

    private void subscribe() {
        locationManager.removeUpdates(this);
        mSubscribed = false;

        boolean hasFine = ActivityCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean hasCoarse = ActivityCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!hasFine && !hasCoarse) {
            Timber.d("permission not granted for location check");
            return;
        }

        Timber.d("enabling location listener updates");

        // GPS_PROVIDER requires ACCESS_FINE_LOCATION; subscribing without it throws SecurityException.
        if (hasFine)
            subscribe(LocationManager.GPS_PROVIDER);

        // Alongside GPS, not instead of it: updates only run for short periods, and a
        // cold GPS may deliver nothing in that time (or ever, indoors).
        subscribe(LocationManager.NETWORK_PROVIDER);
    }

    private void subscribe(String provider) {
        // A provider that is merely switched off is fine: updates begin if the user turns
        // location on later. One the device doesn't have would throw.
        if (!locationManager.getAllProviders().contains(provider)) return;
        locationManager.requestLocationUpdates(provider,
                MIN_TIME_BW_UPDATES_MS, MIN_DISTANCE_CHANGE_FOR_UPDATES_M, this, Looper.getMainLooper());
        mSubscribed = true;
    }

    /** True if the best known fix is no older than maxAgeMs. */
    public boolean hasFixWithin(long maxAgeMs) {
        Location fix = getLocation();
        return fix != null
                && SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos() <= maxAgeMs * 1_000_000L;
    }

    /**
     * Function to get the user's current location
     *
     * @return
     */
    public Location getLocation() {

        boolean hasFine = ActivityCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean hasCoarse = ActivityCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!hasFine && !hasCoarse) {
            Timber.d("permission not granted for location check");
            return null;
        }

        isGPSEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
        isNetworkEnabled = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);

        if ((isGPSEnabled || isNetworkEnabled) && locationManager != null) {
            this.canGetLocation = true;

            // Start from whatever the listener has already cached, then merge in
            // any last-known fixes that are better. Don't unconditionally overwrite
            // — that would discard fresh callback-delivered fixes.
            Location locationNew = currentBestLocation;

            if (isNetworkEnabled) {
                Location networkFix = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (networkFix != null && isBetterLocation(networkFix, locationNew)) {
                    locationNew = networkFix;
                }
            }

            // GPS_PROVIDER requires ACCESS_FINE_LOCATION.
            if (hasFine && isGPSEnabled) {
                Location gpsFix = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (gpsFix != null && isBetterLocation(gpsFix, locationNew)) {
                    locationNew = gpsFix;
                }
            }

            currentBestLocation = locationNew;
            if (currentBestLocation != null) {
                latitude = currentBestLocation.getLatitude();
                longitude = currentBestLocation.getLongitude();
            }
        }

        return currentBestLocation;
    }

    // Picks the "better" of two locations, preferring a significantly fresher fix
    // and otherwise the more accurate one. Modeled on the standard Android
    // isBetterLocation pattern.
    /**
    private static Location pickBetter(Location a, Location b) {
        if (a == null) return b;
        if (b == null) return a;
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        long ageA = nowNanos - a.getElapsedRealtimeNanos();
        long ageB = nowNanos - b.getElapsedRealtimeNanos();
        long twoMinNanos = 2L * 60L * 1_000_000_000L;
        if (ageB - ageA > twoMinNanos) return a;
        if (ageA - ageB > twoMinNanos) return b;
        if (a.hasAccuracy() && b.hasAccuracy()) {
            return a.getAccuracy() <= b.getAccuracy() ? a : b;
        }
        if (a.hasAccuracy()) return a;
        if (b.hasAccuracy()) return b;
        return ageA <= ageB ? a : b;
    }**/

    /**
     * Function to get latitude
     * */
    public double getLatitude() {
        if (currentBestLocation != null) {
            latitude = currentBestLocation.getLatitude();
        }

        // return latitude
        return latitude;
    }

    /**
     * Function to get longitude
     * */
    public double getLongitude() {
        if (currentBestLocation != null) {
            longitude = currentBestLocation.getLongitude();
        }

        // return longitude
        return longitude;
    }

    /**
     * Function to check GPS/wifi enabled
     *
     * @return boolean
     * */
    public boolean canGetLocation() {

        return canGetLocation;

    }

    /**
     * Function to show settings alert dialog On pressing Settings button will
     * lauch Settings Options
     * */
    public void showSettingsAlert() {
        AlertDialog.Builder alertDialog = new AlertDialog.Builder(mContext);

        // Setting Dialog Title
        alertDialog.setTitle("GPS is settings");

        // Setting Dialog Message
        alertDialog
                .setMessage("GPS is not enabled. Do you want to go to settings menu?");

        // On pressing Settings button
        alertDialog.setPositiveButton("Settings",
                new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        Intent intent = new Intent(
                                Settings.ACTION_LOCATION_SOURCE_SETTINGS);
                        mContext.startActivity(intent);
                    }
                });

        // on pressing cancel button
        alertDialog.setNegativeButton("Cancel",
                new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.cancel();
                    }
                });

        // Showing Alert Message
        alertDialog.show();
    }

    @Override
    public void onLocationChanged(Location location) {
        if (location == null) return;

        if (LocationManager.GPS_PROVIDER.equals(location.getProvider()))
            lastGpsFix = newerFix(lastGpsFix, location);

        if (isBetterLocation(location, currentBestLocation)) {
            currentBestLocation = location;
            this.latitude = currentBestLocation.getLatitude();
            this.longitude = currentBestLocation.getLongitude();
        }

    }

    @Override
    public void onProviderDisabled(String provider) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    /**
     * The newest non-mock fix from GPS_PROVIDER, from listener callbacks or the
     * provider's last-known fix, or null. Its getTime() is GNSS-derived UTC.
     */
    public Location getLatestGpsFix() {
        Location fix = lastGpsFix;
        if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            fix = newerFix(fix, locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER));
        }
        return fix;
    }

    private static Location newerFix(Location current, Location candidate) {
        if (candidate == null || isMock(candidate)) return current;
        if (current == null) return candidate;
        return candidate.getElapsedRealtimeNanos() > current.getElapsedRealtimeNanos() ? candidate : current;
    }

    private static boolean isMock(Location location) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? location.isMock() : location.isFromMockProvider();
    }

    /** Determines whether one Location reading is better than the current Location fix
     * @param location  The new Location that you want to evaluate
     * @param currentBestLocation  The current Location fix, to which you want to compare the new one
     */
    protected boolean isBetterLocation(Location location, Location currentBestLocation) {
        if (currentBestLocation == null) {
            // A new location is always better than no location
            return true;
        }

        // Check whether the new location fix is newer or older
        long timeDelta = location.getTime() - currentBestLocation.getTime();
        boolean isSignificantlyNewer = timeDelta > STALENESS_LIMIT;
        boolean isSignificantlyOlder = timeDelta < -STALENESS_LIMIT;
        boolean isNewer = timeDelta > 0;

        // If it's been more than two minutes since the current location, use the new location
        // because the user has likely moved
        if (isSignificantlyNewer) {
            return true;
            // If the new location is more than two minutes older, it must be worse
        } else if (isSignificantlyOlder) {
            return false;
        }

        // Check whether the new location fix is more or less accurate
        int accuracyDelta = (int) (location.getAccuracy() - currentBestLocation.getAccuracy());
        boolean isLessAccurate = accuracyDelta > 0;
        boolean isMoreAccurate = accuracyDelta < 0;
        boolean isSignificantlyLessAccurate = accuracyDelta > 200;

        // Check if the old and new location are from the same provider
        boolean isFromSameProvider = isSameProvider(location.getProvider(),
                currentBestLocation.getProvider());

        // Determine location quality using a combination of timeliness and accuracy
        if (isMoreAccurate) {
            return true;
        } else if (isNewer && !isLessAccurate) {
            return true;
        } else if (isNewer && !isSignificantlyLessAccurate && isFromSameProvider) {
            return true;
        }
        return false;
    }

    /** Checks whether two providers are the same */
    private boolean isSameProvider(String provider1, String provider2) {
        if (provider1 == null) {
            return provider2 == null;
        }
        return provider1.equals(provider2);
    }
}
