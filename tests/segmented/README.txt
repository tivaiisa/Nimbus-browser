Тесты многопоточной загрузки (SegmentedFetch, 3.9.0). Запускаются на обычной JVM, без Android.

1. Тестовые серверы (файл 20 МБ, версия 1 = Random(1001), версия 2 = Random(1002)):
   python3 server.py 18101 20 ''
   python3 server.py 18102 20 drop3       # каждый 3-й ответ обрывается
   python3 server.py 18103 20 norange     # Range игнорируется
   python3 server.py 18104 20 mutate20    # файл меняется на 5-м запросе
   python3 server.py 18105 20 limit4      # 429 при >4 соединениях
2. Компиляция и запуск (sha1/sha2 — SHA-256 версий 1 и 2):
   javac -encoding UTF-8 -d classes ../../src/com/nimbus/browser/SegmentedFetch.java src/com/nimbus/browser/T.java
   java -Dsha1=<sha1> -Dsha2=<sha2> -cp classes com.nimbus.browser.T
