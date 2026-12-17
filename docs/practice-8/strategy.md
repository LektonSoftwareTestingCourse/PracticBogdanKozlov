# Финальная тестовая стратегия СМП

## 1. Контекст и цель тестирования

СМП моделирует авторизацию карточных покупок. Terminal Simulator отправляет покупку в Gateway, Switch определяет эмитента и вызывает Authorization, а Card Management резервирует средства. Синхронно проверяем код ответа, баланс, резерв и счётчики лимитов в PostgreSQL. Отдельно проверяем след в Transaction Logger, которому Switch публикует событие через RabbitMQ, и уведомления о движении средств. [Архитектура СМП](../architecture.md) · [ТЗ Switch](../../tz/03-switch.md).

В сентябре планировали углублённый тест-дизайн Authorization и Card Management, проверку основного маршрута и ограниченную проверку периферии. В декабре ядро покрыто unit-тестами, API-границами, транзакционными проверками PostgreSQL и пятью E2E-сценариями. Из расширений появились проверка DLQ и отказа публикации, реальные измерения штатной нагрузки, отчётность Allure. Осенние классы и границы использованы для статусов карт, баланса и лимитов, pairwise в API применён также к фильтрам поиска Logger. [Стратегия практики 2](../practice-2/test-strategy.md) · [API-отчёт](../practice-5/api-test-report.md) · [Интеграционные тесты](../practice-6/integration-test-report.md) · [E2E-отчёт](../practice-7/e2e-report.md).

**Решение по проверенным сборкам.** Обычная сборка прошла пять сценариев практики 7. У `practice-7-bugs` блокирующие проблемы с денежными инвариантами и потерей аудита, поэтому такой вариант выпускать нельзя. По обычной сборке область вывода ограничена пройденными сценариями, профилем smoke и остаточными рисками ниже. [Сравнение сборок](../practice-7/e2e-report.md#3-прогон-против-сборки-с-дефектами).

Подход опирается на заметки к лекции 15 о разогреве, внешнем TPS и наблюдении очередей и на лекцию 16 о прослеживаемости, рисках и решении по релизу. [Лекция 15, слайды 9–15](https://github.com/LektonSoftwareTestingCourse/Lectures/blob/294b0a2/materials/module-08-ci-cd-strategy/slides/lecture-15.md) · [Лекция 16, слайды 4–17](https://github.com/LektonSoftwareTestingCourse/Lectures/blob/294b0a2/materials/module-08-ci-cd-strategy/slides/lecture-16.md) · [Актуальное задание](https://github.com/LektonSoftwareTestingCourse/Lectures/blob/294b0a2/materials/module-08-ci-cd-strategy/practice/practice-08.md).

## 2. Карта покрытия

Пустая ячейка обозначает отсутствие подтверждения для данного уровня и требования. Ссылки на `SC` ведут к ожиданиям и результатам обычной и дефектной сборок.

| Требование / сервис | Unit | API | Интеграционные | E2E | Нагрузка |
| --- | --- | --- | --- | --- | --- |
| Gateway принимает валидный ISO-запрос, различает ошибки валидации, недоступность и `429` | [Валидация][gateway-unit], [health-check][gateway-health] | [Gateway API][gateway-api], [отказ и rate limiter][failure-api] | | [SC-001][sc1], [SC-005][sc5] | [Внешние TPS, latency и коды][load] |
| Switch находит эмитента по BIN и передаёт контекст транзакции | [Маршрут][switch-unit], [нормализация][switch-normalize] | [Маршрутизация и неизвестный BIN][auth-api] | [Switch → Authorization → Card Management][chain-it] | [SC-001][sc1] | [Поток покупок по BIN 400000][load] |
| Authorization проверяет статус, срок и остаток, применяет накопленные лимиты | [Решения Authorization][auth-unit] | [Баланс, срок, дневной и месячный лимиты][auth-api] | [PostgreSQL upsert лимитов][usage-it], [цепочка покупки][chain-it] | [SC-001][sc1], [SC-002][sc2], [SC-003][sc3] | [Штатные покупки с запасом лимитов][load] |
| Card Management хранит карту и резерв, соблюдает инвариант баланса и однократность возврата | [Лун][luhn-unit], [пагинация][card-unit] | [CRUD, резерв и повтор возврата][cards-api] | [Flyway и уникальность PAN][cards-it], [коммит покупки][chain-it] | [SC-001][sc1], [SC-002][sc2], [SC-004][sc4] | [Создание пула и объём операций][load] |
| Logger получает данные из RabbitMQ, хранит их и отдаёт в поиск | | [Идемпотентность записи, фильтры, CSV][logger-api] | [Доставка покупки][chain-it], [переход в DLQ][dlq-it] | [SC-001][sc1], [SC-003][sc3], [SC-005][sc5] | [Backlog и сверка следа][load] |
| Отказ публикации компенсирует резерв, Notification получает события резерва и возврата | | [Отказ RabbitMQ][failure-api] | | [SC-001][sc1], [SC-004][sc4], [SC-005][sc5] | |
| Simulator управляет профилем, Merchant рассчитывает комиссию | [Клиент комиссии Switch][merchant-unit] | [Run, start, stop и комиссия][sim-api] | [Комиссия со стабом Merchant][chain-it] | | [Start/stop и 5 TPS][load] |
| Dashboard API показывает статистику и последние записи | | [Статистика, recent, charts][logger-api] | | | |

## 3. Карта рисков

Оценка относится к релизу СМП после изменений. Вероятность отражает частоту сценария и уязвимость стыка сервисов. Влияние отражает последствия для денег, аудита и доступности. Прохождение проверки снижает риск только для её условий.

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Проверка и остаток |
| --- | --- | --- | --- | --- | --- |
| R-1 | Покупка с недостаточным балансом создаёт резерв, карта уходит в минус | Средняя | Критическое | Бизнес-отказ частый, финансовое состояние меняется в другом сервисе через HTTP. | [API-граница][auth-api] и [SC-002][sc2]; регрессия подтверждена [BR-001][br1]. Гонка покупок за один остаток открыта. |
| R-2 | Отказ по дневному лимиту потребляет лимит, следующая допустимая покупка отклоняется | Средняя | Высокое | Проверка зависит от накопленного состояния PostgreSQL и границы суток UTC. | [LimitUsageRepositoryIT][usage-it] и [SC-003][sc3]; регрессия [BR-002][br2]. Одновременное пополнение счётчика около границы суток открыто. |
| R-3 | При повторе запроса возврата с тем же RRN деньги зачисляются ещё раз | Высокая | Критическое | Повтор после сетевого таймаута естественен; дефектный образ дал второй успешный возврат дважды. | [CardsContractTest][cards-api] и [SC-004][sc4], дефект [BR-004][br4]. Одновременные повторы открыты. |
| R-4 | При работающем брокере отказ по лимиту не попадает в журнал, аудит теряет финальный исход | Средняя | Высокое | Синхронный ответ и событие публикуются по разным путям, что видно на дефектной сборке. | [SC-003][sc3], дефект [BR-003][br3]; [smoke][load] покрывает след одобренных покупок. |
| R-5 | Ошибка публикации оставляет активный резерв после отказа | Низкая | Критическое | Недоступность брокера редка, но компенсация зависит от дополнительного вызова после финансового изменения. | [FailureContractTest][failure-api] и [SC-005][sc5]; отказ самой компенсации одновременно с ошибкой публикации открыт. |
| R-6 | Консьюмер отстаёт при стабильных ответах Gateway, отчётность запаздывает | Средняя | Высокое | Скорость обработки очереди и ответов Gateway зависит от разных ресурсов; ответ `00` сам по себе доставку не подтверждает. | [Smoke][load] на 5 TPS и [проверка DLQ][dlq-it] для ошибочной обработки; долгое отставание и догон после рестарта открыты. |
| R-7 | Таймаут зависимости ухудшает p95 и провоцирует повторные запросы | Средняя | Высокое | Синхронный маршрут проходит несколько сервисов, а ретраи повышают число внутренних запросов. | [Клиент Authorization][switch-auth], [отказ Switch][failure-api], [p95 в smoke][load]; порог насыщения при росте потока открыт. |
| R-8 | После повторной доставки outbox пользователь видит два уведомления | Средняя | Среднее | Доставка и подтверждение события разделены; сбой между ними может вызвать повтор. | [SC-001][sc1] и [SC-004][sc4] сверяют одиночные события. Повторная доставка после рестарта консьюмера открыта. |

## 4. Сводка дефектов практики 7

| Баг | Severity / приоритет | Звено | Наблюдение | Статус |
| --- | --- | --- | --- | --- |
| [BR-001][br1] | Критическая / P0 | Данные | После `51` корректный ответ скрывает резерв и баланс −500. | Воспроизведён 2/2 на `practice-7-bugs`, SC-002 прошёл на обычной сборке. |
| [BR-004][br4] | Критическая / P0 | Ответ, данные, асинхронный след | Второй HTTP 200 по тому же RRN, баланс 11 500 вместо 10 000, два возврата и два уведомления. | Воспроизведён 2/2 на `practice-7-bugs`, SC-004 прошёл на обычной сборке. |
| [BR-002][br2] | Высокая / P1 | Данные | После `61` дневной и месячный расход меняется с `1000:1000` на `2500:2500`. | Воспроизведён 2/2 на `practice-7-bugs`, SC-003 прошёл на обычной сборке. |
| [BR-003][br3] | Высокая / P1 | Асинхронный след | Ответ `61` получен, в Logger отсутствует строка об отказе. | Воспроизведён 2/2 на `practice-7-bugs`, SC-003 прошёл на обычной сборке. |

Две критические проблемы повреждают финансовые данные. По звеньям три дефекта меняют данные, два затрагивают асинхронный след, один даёт неверный ответ. Группы пересекаются. Сквозная сверка локализовала два дефекта в одном сценарии SC-003. [Доказательства практики 7](../practice-7/e2e-report.md#4-баг-репорты).

## 5. Метрики

### Allure в GitHub Actions

`java-services` пишет результаты JUnit 5 для Gateway, Switch, Authorization и Card Management. `e2e-tests` пишет результаты TestNG по пяти сценариям практики 7. Общий шаг собирает Allure 2 после тестов, если появились результаты, и восстанавливает историю по ветке и набору. Архивы отчёта и истории хранятся 30 дней. [Генерация и восстановление истории](../../.github/actions/allure-report/action.yml) · [CI](../../.github/workflows/ci.yml) · [E2E](../../.github/workflows/e2e-tests.yml).

| Набор | Прогоны | Опубликованные отчёты |
| --- | --- | --- |
| Unit | [CI #23, Trend из трёх прогонов](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375) | [Gateway](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17146256142), [Switch](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17145009564), [Authorization](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17145531897), [Card Management](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17146191269) |
| E2E | [#3](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50115693437) · [#4, Trend из двух прогонов](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50116565193#summary-154527407774) | [Allure E2E #4](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50116565193/artifacts/17146405935) |

Во всех трёх прогонах CI № 21–23 прошли **100 unit-тестов** в четырёх модулях. Снимки из прогона № 23 показывают количество тестов и Trend по каждому модулю.

- 18 тестов. [Gateway](img/allure-unit-gateway.png)
- 61 тест. [Switch](img/allure-unit-switch.png)
- 11 тестов. [Authorization](img/allure-unit-authorization.png)
- 10 тестов. [Card Management](img/allure-unit-card-management.png)

На снимке E2E Trend видны прогоны № 3 и № 4, по пять успешных сценариев в каждом. [Скриншот Allure E2E](img/allure-e2e-trend.png).

После скачивания распакуйте архив и отдайте каталог через `python3 -m http.server 8000 --bind 127.0.0.1 --directory <каталог-отчёта>`. В `http://127.0.0.1:8000` открывается главная страница с графиком Trend, Suites показывает отдельные тесты и ссылки на сценарии. [Документация Allure о переносе истории](https://allurereport.org/docs/history-and-retries/).

### Тренд покрытия ветвей

Доля — `covered / (covered + missed)` из корневого `BRANCH` каждого `jacoco.xml`. Для трёх строк взяты артефакты соответствующих CI-прогонов. [Расчёт в сводке CI #23](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375#summary-154531379812) · [Скрипт расчёта](../../scripts/jacoco-trend.py).

| Прогон | Gateway | Switch | Authorization | Card Management |
| --- | ---: | ---: | ---: | ---: |
| [CI #21](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50115693469) | 18/166 (10,8%) | 70/72 (97,2%) | 17/108 (15,7%) | 21/219 (9,6%) |
| [CI #22](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50116565287) | 18/166 (10,8%) | 70/72 (97,2%) | 17/108 (15,7%) | 21/219 (9,6%) |
| [CI #23](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375) | 18/166 (10,8%) | 70/72 (97,2%) | 17/108 (15,7%) | 21/219 (9,6%) |

Значения стабильны во всех трёх прогонах. В этой серии менялись отчётность и способ запуска нагрузки, набор проверок ветвей остался прежним. Switch проходит свой порог 70%, у `AuthorizationClient` остаются две ветви. У Gateway без unit-покрытия остаются ветви обработки downstream-ошибок и состояния circuit breaker, у Authorization — ветви клиента Card Management, у Card Management частично покрыт `CardServiceImpl`. Некоторые из этих путей проверяются HTTP и интеграционными сценариями. Из закона Гудхарта следует выбирать следующую проверку по финансовому или эксплуатационному риску, а по JaCoCo находить место в коде. [JaCoCo Gateway](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17144523534) · [JaCoCo Switch](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17145852076) · [JaCoCo Authorization](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17144259957) · [JaCoCo Card Management](https://github.com/LektonSoftwareTestingCourse/PracticBogdanKozlov/actions/runs/50117393375/artifacts/17146306150).

### Нагрузочный smoke

За 315 секунд Gateway обработал 1 555 покупок при заданных 5 TPS. Клиентский p95 **165,485 мс**, серверный **165,423 мс**. Ошибок **0%**, фактический поток **4,936 TPS** (−1,27% к цели). В Logger найдены все **1 555** записей, p95 до приёма консьюмером **159,18 мс**, накопления очереди в срезах не было. При зафиксированном потоке система выполнила пороги задержки, ошибок и доставки следа. [Отчёт, разбор отклонения и снимки](load-report.md).

## 6. Что осталось непроверенным

| Пробел | Почему | Остаточный риск |
| --- | --- | --- |
| Конкурентные покупки по одной карте у границы лимита и одновременные возвраты по одному RRN | Сквозные сценарии выполняют операции последовательно, а smoke раздаёт покупки случайно по картам с большим запасом средств. | R-1–R-3. Два запроса могут одновременно использовать один доступный остаток или создать двойной возврат. |
| Перезапуск Logger / Notification с накопленной очередью, повторная доставка outbox | Отдельно проверено DLQ для ошибочного сообщения и недоступность брокера при публикации. Smoke измерял исправный контур. | R-4, R-6, R-8. След может долго догонять поток или появляться повторно после сбоя. |
| Длительная работа, ступени TPS, рост БД и автоскейлинг | Выполнен один стационарный профиль на локальном стенде с фиксированным числом реплик. | R-6, R-7. Точка насыщения, накопительные утечки и поведение при масштабировании остаются неизвестными. |
| Компенсация при одновременном отказе RabbitMQ и Card Management | SC-005 моделирует отказ публикации при доступном карточном сервисе. | R-5. Может остаться активный резерв, требующий повторного отката или ручной сверки. |
| Пользовательский путь Dashboard в браузере | Использованы API-проверки статистики и поиска и сборка фронтенда. | После успешной записи в Logger пользователь может увидеть устаревшие или ошибочно отфильтрованные данные. |

## 7. Рекомендации

1. **R-1–R-3, денежные гонки.** Добавить параллельные покупки на границе одного остатка и параллельные возвраты одного RRN на PostgreSQL. Проверять итоговую сумму резервов и единственность возврата после коммита, чтобы ловить ошибки, скрытые отдельными ответами.
2. **R-4, R-6 и R-8, неполный или повторный след.** Добавить сценарий паузы и восстановления консьюмера. Сверить уникальные `(terminalId, stan)` и RRN в Logger и Notification до паузы и после разбора очереди. Это даст измерение восстановления и обнаружит потери и дубли.
3. **R-5, незавершённая компенсация.** Проверить одновременный отказ публикации и карточного rollback. Проверять сохранение причины и отсутствие потерянного резерва после восстановления зависимости, чтобы выяснить, когда нужна повторная компенсация.
4. **R-7, деградация синхронного маршрута.** На выделенном стенде накопить baseline p95 и throughput для фиксированного профиля и отдельно сравнить их со ступенчатым прогоном. Динамика p95, пула БД и очереди поможет локализовать звено, где задержка растёт раньше ошибок.

[gateway-unit]: ../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java
[gateway-health]: ../../services/gateway/src/test/java/com/processing/gateway/health/HealthServiceTest.java
[switch-unit]: ../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java
[switch-normalize]: ../../services/switch/src/test/java/com/processing/service/AuthorizationRequestNormalizerTest.java
[switch-auth]: ../../services/switch/src/test/java/com/processing/service/AuthorizationClientTest.java
[auth-unit]: ../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java
[luhn-unit]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/LuhnValidatorTest.java
[card-unit]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java
[merchant-unit]: ../../services/switch/src/test/java/com/processing/service/MerchantAcquirerClientTest.java
[gateway-api]: ../../services/api-tests/src/test/java/com/processing/api/GatewayContractTest.java
[failure-api]: ../../services/api-tests/src/test/java/com/processing/api/FailureContractTest.java
[auth-api]: ../../services/api-tests/src/test/java/com/processing/api/AuthorizationContractTest.java
[cards-api]: ../../services/api-tests/src/test/java/com/processing/api/CardsContractTest.java
[logger-api]: ../../services/api-tests/src/test/java/com/processing/api/LoggerContractTest.java
[sim-api]: ../../services/api-tests/src/test/java/com/processing/api/SimulatorsContractTest.java
[chain-it]: ../../services/switch/src/test/java/com/processing/integration/TransactionChainIT.java
[usage-it]: ../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java
[cards-it]: ../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java
[dlq-it]: ../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLoggerDlqIT.java
[sc1]: ../practice-7/e2e-report.md#sc-001-покупка-approved
[sc2]: ../practice-7/e2e-report.md#sc-002-недостаточно-средств
[sc3]: ../practice-7/e2e-report.md#sc-003-превышение-накопленного-дневного-лимита
[sc4]: ../practice-7/e2e-report.md#sc-004-возврат-и-повтор-по-тому-же-rrn
[sc5]: ../practice-7/e2e-report.md#sc-005-недоступность-rabbitmq-при-публикации
[br1]: ../practice-7/e2e-report.md#br-001-отказ-из-за-недостатка-средств-создаёт-резерв-и-уводит-баланс-карты-в-минус
[br2]: ../practice-7/e2e-report.md#br-002-отказ-по-дневному-лимиту-увеличивает-дневной-и-месячный-расход
[br3]: ../practice-7/e2e-report.md#br-003-отказ-по-лимиту-не-попадает-в-transaction-logger-при-работающем-брокере
[br4]: ../practice-7/e2e-report.md#br-004-повтор-возврата-по-тому-же-rrn-второй-раз-увеличивает-баланс
[load]: load-report.md
