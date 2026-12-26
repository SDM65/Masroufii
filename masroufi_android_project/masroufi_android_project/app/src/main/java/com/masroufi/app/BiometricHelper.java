package com.masroufi.app;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;

final class BiometricHelper {

    interface AuthListener {
        void onResult(boolean success);
    }

    static int getStatus(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return -1;
        }
        try {
            BiometricManager bm = activity.getSystemService(BiometricManager.class);
            if (bm == null) {
                return -1;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return bm.canAuthenticate(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK
                                | BiometricManager.Authenticators.DEVICE_CREDENTIAL
                );
            }
            return bm.canAuthenticate();
        } catch (Exception e) {
            return -1;
        }
    }

    @SuppressWarnings("deprecation")
    static void authenticate(Activity activity, AuthListener listener) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            listener.onResult(false);
            return;
        }
        try {
            BiometricPrompt.Builder builder = new BiometricPrompt.Builder(activity)
                    .setTitle("فتح مصروفي")
                    .setSubtitle("استعمل البصمة أو قفل شاشة الهاتف");

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK
                                | BiometricManager.Authenticators.DEVICE_CREDENTIAL
                );
            } else {
                builder.setDeviceCredentialAllowed(true);
            }

            BiometricPrompt prompt = builder.build();
            prompt.authenticate(
                    new CancellationSignal(),
                    activity.getMainExecutor(),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            listener.onResult(true);
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, CharSequence errString) {
                            listener.onResult(false);
                        }
                    }
            );
        } catch (Exception e) {
            listener.onResult(false);
        }
    }
}
