package ru.alarm.clean;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

public class AlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        SharedPreferences prefs = AlarmScheduler.prefs(context);

        if (AlarmScheduler.ACTION_ALARM.equals(action)) {
            /* Какой будильник сработал: id передаётся extra при постановке. */
            int id = intent.getIntExtra(AlarmScheduler.EXTRA_ALARM_ID, 0);
            String kEnabled = AlarmScheduler.key(id, "enabled");

            /* Фильтр опоздавших доставок: после «Отключить совсем» (или выключения)
               настройки будильника enabled=false, поэтому любая запоздавшая
               доставка каналов игнорируется и заново не звонит. */
            if (!prefs.getBoolean(kEnabled, false)) {
                AlarmScheduler.logLine(context, "ALARM " + id + " при выключенном будильнике — " +
                        "игнорирую (опоздавшая доставка)");
                AlarmScheduler.cancelAlarmPending(context, id);
                return;
            }

            /* Дедупликация: будильник ставится двумя каналами (setAlarmClock +
               setExactAndAllowWhileIdle). Если система выполнила оба — второй
               срабатыванием в течение 90 с игнорируем, чтобы не звонить дважды.
               Счётчик per-alarm: два разных будильника друг другу не мешают. */
            long now = System.currentTimeMillis();
            String kLast = AlarmScheduler.key(id, "lastFiredAt");
            long lastFired = prefs.getLong(kLast, 0);
            if (lastFired > 0 && now - lastFired < 90_000) {
                AlarmScheduler.logLine(context, "ALARM " + id + ": дубликат через "
                        + (now - lastFired) / 1000 + " с — пропускаю");
                return;
            }

            boolean repeat = prefs.getBoolean(AlarmScheduler.key(id, "repeat"), true);
            String sound = AlarmScheduler.alarmSoundUri(prefs, id);
            String label = prefs.getString(AlarmScheduler.key(id, "label"), "");
            AlarmScheduler.logLine(context, "ALARM " + id + " СРАБОТАЛ ("
                    + (label.isEmpty() ? "без названия" : label)
                    + "), repeat=" + repeat
                    + ", звук=" + (sound == null || sound.isEmpty() ? "по умолчанию" : "свой"));

            prefs.edit()
                    .putLong(kLast, System.currentTimeMillis())
                    .putInt(AlarmScheduler.key(id, "snoozeCount"), 0)
                    .apply();

            /* Сервис звонка — первым: раньше перепланирование следующего
               (IPC в AlarmManager + журнал) шло до старта звука и добавляло
               задержку на критическом пути. Дедуп по lastFiredAt (выше)
               защищает от второго канала в любом порядке. */
            try {
                AlarmService.start(context, sound, false, id);
                AlarmScheduler.logLine(context, "ALARM " + id + ": сервис запущен");
            } catch (Exception exception) {
                AlarmScheduler.logLine(context, "ALARM " + id + ": сервис НЕ запустился: " + exception);
            }
            if (repeat) {
                /* Повторяющийся — сразу ставим следующий звонок. */
                AlarmScheduler.scheduleNextRepeat(context, id);
            } else {
                /* Одноразовый — гасим (но отложенный канал оставляем: сноуз ещё может звонить). */
                prefs.edit()
                        .putBoolean(kEnabled, false)
                        .putLong(AlarmScheduler.key(id, "triggerAt"), 0)
                        .apply();
                AlarmScheduler.cancelPendingAlarmOnly(context, id);
            }
        } else if (AlarmScheduler.ACTION_PREPARE.equals(action)) {
            /* За 12 секунд до звонка: тихо готовим интернет-радио. */
            int id = intent.getIntExtra(AlarmScheduler.EXTRA_ALARM_ID, 0);
            long now = System.currentTimeMillis();
            long window = RadioPrewarm.LEAD_MS + 5000L;
            long main = prefs.getLong(AlarmScheduler.key(id, "triggerAt"), 0);
            long snooze = prefs.getLong(AlarmScheduler.key(id, "snoozeAt"), 0);
            boolean enabled = prefs.getBoolean(AlarmScheduler.key(id, "enabled"), false);

            long target = 0;
            if (snooze > now && snooze - now <= window) {
                target = snooze;
            } else if (enabled && main > now && main - now <= window) {
                target = main;
            }
            if (target == 0) {
                AlarmScheduler.logLine(context, "PREPARE " + id + ": уже неактуален — пропускаю");
                return;
            }
            if (AlarmService.running) {
                AlarmScheduler.logLine(context, "PREPARE " + id + ": уже звенит другой будильник");
                return;
            }
            String sound = target == snooze
                    ? prefs.getString(AlarmScheduler.key(id, "snoozeSound"), "")
                    : "";
            if (sound == null || sound.isEmpty()) {
                sound = AlarmScheduler.alarmSoundUri(prefs, id);
            }
            if (!RadioPrewarm.isStream(sound)) {
                return;
            }
            AlarmScheduler.logLine(context, "PREPARE " + id + ": готовлю радио за "
                    + (target - now) / 1000 + " с");
            RadioPrepService.start(context, sound);
        } else if (AlarmScheduler.ACTION_SNOOZE.equals(action)) {
            int id = intent.getIntExtra(AlarmScheduler.EXTRA_ALARM_ID, 0);
            /* Звук сноуза зафиксирован в момент «Отложить»; запасной вариант —
               основной звук будильника (если запись не сохранилась). */
            String sound = prefs.getString(AlarmScheduler.key(id, "snoozeSound"), "");
            if (sound == null || sound.isEmpty()) {
                sound = AlarmScheduler.alarmSoundUri(prefs, id);
            }
            AlarmScheduler.logLine(context, "SNOOZE " + id + " сработал");
            prefs.edit().putLong(AlarmScheduler.key(id, "snoozeAt"), 0).apply();
            try {
                AlarmService.start(context, sound, false, id);
            } catch (Exception exception) {
                AlarmScheduler.logLine(context, "snooze " + id + ": сервис НЕ запустился: " + exception);
            }
        }
    }
}
