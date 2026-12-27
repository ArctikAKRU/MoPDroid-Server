package org.loa.companion;

import android.content.Context;
import android.os.PowerManager;

import org.loa.companion.core.TimedWakeLease;

final class AndroidWakeLock {
    private AndroidWakeLock() {
    }

    static TimedWakeLease create(Context context, String tag, long timeoutMs) {
        try {
            if (context == null) {
                return new TimedWakeLease(null, timeoutMs);
            }
            PowerManager power = context.getSystemService(PowerManager.class);
            if (power == null) {
                return new TimedWakeLease(null, timeoutMs);
            }
            final PowerManager.WakeLock lock = power.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, tag);
            if (lock == null) {
                return new TimedWakeLease(null, timeoutMs);
            }
            lock.setReferenceCounted(false);
            return new TimedWakeLease(new TimedWakeLease.Lock() {
                @Override
                public boolean isHeld() {
                    return lock.isHeld();
                }

                @Override
                public void acquire(long timeout) {
                    lock.acquire(timeout);
                }

                @Override
                public void release() {
                    lock.release();
                }
            }, timeoutMs);
        } catch (RuntimeException ignored) {
            return new TimedWakeLease(null, timeoutMs);
        }
    }
}
