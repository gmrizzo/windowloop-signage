package local.kiosk.launcher;

import android.app.admin.DeviceAdminReceiver;

/**
 * Geräteadministrator nur für lockNow() (TV in Standby schalten, wie die Power-Taste).
 * Aktivieren (einmalig per adb):
 *   adb shell dpm set-active-admin --user 0 local.kiosk.launcher/.AdminReceiver
 * Entfernen: POST /power/admin-remove (die App gibt die Rolle selbst ab).
 */
public class AdminReceiver extends DeviceAdminReceiver {
}
