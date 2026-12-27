# Потоковый анализатор логов

Из корня репозитория запустите один из сценариев.

```bash
./gradlew :homework:run
./gradlew :homework:run --args='mixed --url http://127.0.0.1:8080/logs --report services.txt'
./gradlew :homework:run --args='follow --input homework/examples/application.ndjson'
./gradlew :homework:run --args='--help'
./gradlew :homework:test
```

Сценарий по умолчанию читает демонстрационный файл один раз. Для `mixed` предварительно запустите
`./gradlew :log-server:run` в отдельном терминале. Сценарий `follow` обрабатывает записи по мере дописывания
строк в файл и останавливается по Ctrl+C.

Конфигурации находятся в [Demo.kt](src/main/kotlin/ru/hse/logs/Demo.kt). Чтобы использовать свои правила, объявите
`sources`, `analyzers` и при необходимости `reports` по [условию](../kotlin-big-homework.md) и передайте их
в `runAnalysis`. Для встроенного HTTP-клиента при запуске через собственную точку входа передайте JVM
`-Djdk.httpclient.redirects.retrylimit=1`, чтобы повторами управлял только анализатор.

Снимок начинается строкой с именем отчёта, именем анализатора и числом записей. Далее идут строки
`variable<TAB>имя<TAB>значение` и заголовки счётчиков `counter<TAB>имя`. Ключи и значения счётчика
выводятся строками `key<TAB>ключ<TAB>количество`. Табуляции, переводы строк и обратные косые черты внутри
полей экранируются, чтобы одно поле не разбивало строку вывода.
