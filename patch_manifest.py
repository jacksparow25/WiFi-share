p = 'android/app/src/main/AndroidManifest.xml'
s = open(p).read()

perms = ['INTERNET', 'ACCESS_NETWORK_STATE', 'CHANGE_NETWORK_STATE', 'ACCESS_WIFI_STATE', 'CHANGE_WIFI_STATE',
         'ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION', 'WAKE_LOCK', 'FOREGROUND_SERVICE',
         'FOREGROUND_SERVICE_CONNECTED_DEVICE', 'POST_NOTIFICATIONS', 'REQUEST_INSTALL_PACKAGES']
add = ''.join(f'    <uses-permission android:name="android.permission.{n}" />\n'
              for n in perms if f'android.permission.{n}"' not in s)
add += '    <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES" android:usesPermissionFlags="neverForLocation" />\n'
add += '    <uses-feature android:name="android.hardware.touchscreen" android:required="false" />\n'
add += '    <uses-feature android:name="android.software.leanback" android:required="false" />\n'
add += '    <uses-feature android:name="android.hardware.wifi.direct" android:required="false" />\n'

s = s.replace('<application', add + '    <application\n        android:banner="@mipmap/ic_launcher"', 1)
s = s.replace('<category android:name="android.intent.category.LAUNCHER" />',
              '<category android:name="android.intent.category.LAUNCHER" />\n                '
              '<category android:name="android.intent.category.LEANBACK_LAUNCHER" />', 1)
s = s.replace('</application>',
              '    <service android:name=".ShareService" android:exported="false" '
              'android:foregroundServiceType="connectedDevice" />\n    </application>', 1)
open(p, 'w').write(s)
assert 'ShareService' in s and 'LEANBACK_LAUNCHER' in s
