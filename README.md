# Tenda VPN

Простое Android-приложение для запуска [youtubeUnblock](https://github.com/Waujito/youtubeUnblock) на роутере **Tenda AC6**. Телефон загружает бинарь на роутер, настраивает firewall и запускает обход блокировок. Root на телефоне не требуется.

Приложение само определяет IP телефона и gateway сети Wi-Fi, проверяет страницу `Tenda Web Master` и доступность YouTube. Большая кнопка показывает состояние и позволяет включить или отключить обход. Общий таймаут проверки — 3 секунды.

Домен `www.youtube.com` резолвится параллельно через DNS-over-TLS [Cloudflare](https://developers.cloudflare.com/1.1.1.1/encryption/dns-over-tls/), [Google](https://developers.google.com/speed/public-dns/docs/dns-over-tls) и [Quad9](https://docs.quad9.net/services/). Используется первый корректный ответ; если DoT недоступен, приложение переходит на системный DNS сети Wi-Fi. HTTPS-запрос отправляется на полученный IP с исходным именем сервера и проверкой TLS-сертификата.

После запуска выполняются две независимые проверки YouTube, до 3 секунд каждая. Установка считается успешной, если хотя бы одна получила HTTP 204. Откат выполняется, если обе проверки неудачны.

При отключении удаляются правила firewall, включая правило `OUTPUT` с меткой `32768/32768`, останавливается процесс и удаляется загруженный файл. После операции приложение закрывает telnet на роутере.

## Использование

1. Подключитесь к Wi-Fi роутера Tenda.
2. Откройте настройки и задайте пароль веб-интерфейса. Посмотреть сохранённый пароль нельзя, можно только заменить.
3. При необходимости выберите свой бинарь youtubeUnblock и измените команду запуска. Бинарь по умолчанию уже встроен.
4. Нажмите большую кнопку. Ход выполнения отображается в логах.

Рассчитано на Tenda с интерфейсом и способом включения telnet, совместимыми с AC6. Android 6.0 и новее, ARM32 и ARM64.

## Сборка

Нужны JDK 17, Android SDK 35 и Gradle 8.10.2. Откройте проект в Android Studio или выполните:

```sh
gradle :app:assembleDebug
```

Ключи подписи, личные настройки, готовые APK и кеши в репозиторий не входят. Для подписи release можно локально создать `local-signing/signing.properties` с полями `keystore.file`, `keystore.password`, `key.alias`, `key.password`. Без этого файла release собирается без подписи.

## youtubeUnblock

- [Исходный проект и документация](https://github.com/Waujito/youtubeUnblock)
- [Релизы и готовые бинарные файлы](https://github.com/Waujito/youtubeUnblock/releases)

Встроенный бинарь находится в `app/src/main/assets/youtubeUnblock` и выполняется на роутере.

Логотип Tenda: [источник](https://commons.wikimedia.org/wiki/File:Tenda_logo.svg).
