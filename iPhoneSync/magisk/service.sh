#!/system/bin/sh
MODDIR=${0%/*}

# Ждем полной загрузки Android
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 3
done

# Даем системе еще 8 секунд на стабилизацию Bluetooth и PackageManager
sleep 8

# Добавляем в белый список энергосбережения и снимаем фоновые ограничения ZUXOS
dumpsys deviceidle whitelist +com.sync.iphonesync >/dev/null 2>&1 || true
am set-standby-bucket com.sync.iphonesync active >/dev/null 2>&1 || true
cmd appops set com.sync.iphonesync RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
cmd appops set com.sync.iphonesync RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true

# Разрешаем NotificationListener для управления медиа
cmd notification allow_listener com.sync.iphonesync/com.sync.iphonesync.MediaListener >/dev/null 2>&1 || true

# Предоставляем Bluetooth разрешения и уведомления
pm grant com.sync.iphonesync android.permission.BLUETOOTH_CONNECT >/dev/null 2>&1 || true
pm grant com.sync.iphonesync android.permission.BLUETOOTH_SCAN >/dev/null 2>&1 || true
pm grant com.sync.iphonesync android.permission.ACCESS_FINE_LOCATION >/dev/null 2>&1 || true
pm grant com.sync.iphonesync android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

# Запускаем фоновую службу
am start-foreground-service -n com.sync.iphonesync/.SyncService >/dev/null 2>&1 || true
