# Проверка сетевого слоя Minecraft 26.4

[Проект Steam2World](../ARCHITECTURE.md) · Mego · 30 декабря 2026 г.

**Результат — 6 из 6.** В отдельной JVM на Windows два экземпляра `net.minecraft.network.Connection` обменялись данными через собственные каналы Netty. Minecraft распознал оба как сетевые (`isMemoryConnection() == false`). Тест не открывает сокеты. Транспорт Steam здесь заменяет передача массивов байтов в памяти.

## Что проверено

[ChannelProbe.java](dev/mego/s2w/research/ChannelProbe.java) использует настоящие `Connection.fromChannel`, кодеки и обработчики кадров из JAR игры. Тестовый `Wire` наследует `AbstractChannel`. Обработчики пакетов заменены тестовыми слушателями, которые регистрируют полученные пакеты и переключают протоколы. Игровой мир не создаётся.

1. Гость последовательно кодирует `ClientIntentionPacket` и `ServerboundHelloPacket`. Стенд объединяет записи в один массив и заново нарезает его. Хост проверяет намерение `LOGIN`, протокол 778, имя и идентификатор тестового профиля.
2. Хост отправляет `ClientboundCustomQueryPacket` с 786 432 псевдослучайными байтами. Стенд передаёт блоки до 16 КиБ. В первом сценарии он дополнительно разделяет три байта VarInt длины. После сборки и возможной распаковки стенд сравнивает всё тело побайтно перед декодером, поскольку ванильный клиент отбрасывает неизвестное содержимое запроса. Затем проверяет идентификаторы декодированного пакета.
3. Стенд воспроизводит переключения `LOGIN → CONFIGURATION → PLAY` с синтетическим профилем и пустым набором игровых реестров для кодеков `PLAY`. Пакеты `KeepAlive` идут в обе стороны. Проверяются значение ответа, отсутствие лишних пакетов и закрытие каналов. Сжатие включается через API соединения напрямую.

| Разбиение коротких пакетов | Сжатие выключено | Сжатие включено, порог 256 Б |
|---|---:|---:|
| По 1 байту | Пройдено | Пройдено |
| До 7 байт | Пройдено | Пройдено |
| До 16 КиБ, включая склейку рукопожатия и Hello | Пройдено | Пройдено |

Размер закодированного большого запроса составил 786 447 Б без сжатия и 786 696 Б со сжатием. Небольшое увеличение ожидаемо для псевдослучайных данных. Это проверка сохранности и порядка байтов. Она не измеряет пропускную способность Steam.

**Пока не проверено** подключение к живому серверу Fabric, авторизация, согласование ключей и сжатия, серверная регистрация гостей, модификации реестров, загрузка чанков, нативный SDK, маршруты SDR, поведение при перегрузке и длительная игра. Синхронное накопление данных и остановка группы Netty допустимы только в отдельной JVM стенда. Мод не должен останавливать общую группу игры.

## Как повторить

Нужны JDK 25 в `PATH`, Python 3.11+ и уже заполненный кэш Fabric Loom для Java Edition 26.4. [Скрипт](probe.py) использует `GRADLE_USER_HOME` либо домашний каталог `.gradle`, проверяет контрольные суммы клиента и зависимостей из метаданных, запускает исходник Java во временном каталоге и не скачивает файлы. Выполнять из корня проекта.

```powershell
python -X utf8 research/probe.py
```

При успехе вывод содержит шесть строк `PASS`, код завершения 0. При проверке JDK 25 выдавал предупреждение об устаревшем вызове `sun.misc.Unsafe` из JOML 1.10.9. Оно не остановило тест.

## Проверка конкретной версии

Исходная точка — [релиз Java Edition 26.4](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4). SHA-1 файла `minecraft-client.jar` в кэше совпал со значением `4c2bf9e253762186ec9d85a4583ace96caa2a82e` в `mojang_minecraft_info.json`. В `version.json` указаны протокол 778, Java 25 и версия мира 5136. В метаданных библиотек указаны Netty 4.2.19.Final и authlib 13.0.85. Отдельно изучены интерфейсы и mixin-классы [Fabric API 0.169.4+26.4](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.169.4%2B26.4/). Стенд работает без преобразования байткода Fabric.

| Что проверено через `javap -p -c` | Что это означает для мода |
|---|---|
| `IntegratedServer.initServer`, `publishServer`, `isPublished` | При старте включена аутентификация. Публикация запускает TCP с адресом `null` и `LanServerPinger`. В `MultiplayerScope` есть только `OFF` и `LAN`. |
| `Minecraft.runTick`, `pauseGame`, `isMultiplayerServer`, `KickCommand.kickPlayers` | Без адаптации признака публикации меню хоста может остановить игру, а команда исключения игрока сочтёт мир одиночным. |
| `Connection.fromChannel`, `channelActive`, `isMemoryConnection` | Настраиваются сетевые кодеки, тайм-аут чтения 30 с и синхронная регистрация в `EventLoopGroupHolder.local()`. Канал должен выдать адрес при активации. Реальные `LocalChannel` и `LocalServerChannel` имеют особую семантику. |
| `ServerConnectionListener$1.initChannel`, `ServerConnectionListener.tick` | Входящие соединения попадают в приватную очередь `pendingConnections`. Сервер сам переносит их в активный список. |
| `ConnectScreen$1.run` и `ConnectScreen.tick` | Нужны инициализация протокола, отправка Hello и обслуживание соединения до передачи клиентскому игровому циклу. |
| `ServerLoginPacketListenerImpl.handleHello` и `IntegratedServer.isSingleplayerOwner` | Сравнение с именем хозяина выполняется без учёта регистра. Защита владельца нужна до выбора его профиля. |
| `ClientHandshakePacketListenerImpl.lambda$handleKey$0`, `ServerLoginPacketListenerImpl$1.run` | Клиент по-разному обрабатывает сбой проверки для LAN и обычного сервера. Встроенный сервер допускает переход к локальному профилю при некоторых сбоях проверки. |
| `ServerLoginPacketListenerImpl.verifyLoginAndFinishConnectionSetup` | Сервер вызывает `canPlayerLogin` и затем способен отключить текущего игрока с совпавшим UUID. Конфликт следует отклонить раньше. |
| `fabric-networking-api-v1 6.4.10+76502a6c72` | `ServerLoginPacketListenerImplMixin` уже перехватывает вызов проверки в `tick` для login-запросов. Второй перехват того же вызова создаст риск конфликта. |

Пример локальной проверки в PowerShell при стандартном расположении кэша

```powershell
$mc = Join-Path $HOME '.gradle\caches\fabric-loom\26.4\minecraft-client.jar'
Get-FileHash -LiteralPath $mc -Algorithm SHA1
javap -p -c -classpath $mc net.minecraft.network.Connection net.minecraft.client.server.IntegratedServer
javap -p -c -classpath $mc 'net.minecraft.server.network.ServerConnectionListener$1' net.minecraft.server.network.ServerLoginPacketListenerImpl 'net.minecraft.server.network.ServerLoginPacketListenerImpl$1'
```
