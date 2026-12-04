# MegaAgent Harness 2.0 — архитектура и план внедрения

## Цель

Собственный Android-first harness для Bonsai 2 4B. Harness, а не модель, владеет состоянием задачи, разрешениями, исполнением инструментов, повторными попытками, проверкой результата и завершением. Никакой обязательной облачной зависимости и никакого исполнения произвольного кода, сгенерированного моделью.

## Что сохраняем

- BonsaiNativeBackend и прямой быстрый маршрут обычного чата.
- AgentToolRegistry, AgentToolExecutor, ToolInputSchema и CapabilityPolicy.
- Существующие host handlers: web search, browser, SAF-файлы, Android Accessibility, локальная память, навыки и черновики задач.
- Проверку схем, run allowlist, scoped grants, host read-back evidence, отмену coroutine и запрет ложных заявлений об успехе.
- Текущий JSON/Qwen XML parser как совместимый адаптер, а не как источник полномочий.

## Референсы и заимствуемые идеи

- Hugging Face smolagents: прозрачный ReAct цикл и append-only observations.
- OpenHands Software Agent SDK: разделение conversation state, событий и исполнения.
- mini-SWE-agent: линейная воспроизводимая история шагов и простые независимые вызовы.
- LangChain4j: типизированные tool contracts, memory, guardrails и тестируемые интерфейсы.
- Android Developers Agent Harness guidance: foundation / capabilities / execution, hooks на стороне host, контекстная компактизация и проверяемые критерии завершения.

Мы переносим архитектурные идеи, но не Python runtime, shell-first модель или тяжёлую серверную инфраструктуру. Никакой из этих проектов не добавляется как обязательная Android dependency.

## Целевая схема

1. Task Router — отделяет обычный чат, задачу с инструментами и многошаговую задачу. Обычный чат остаётся на коротком пути.
2. Context Builder — собирает системные правила, актуальную историю, релевантную память и только нужные навыки; ограничивает контекст по бюджету модели.
3. Tool Catalog — подбирает инструменты по описанию, категориям и синонимам; при неопределённости использует CLI discovery. Полная схема всегда проверяется host-стороной.
4. Planner — для сложных задач формирует проверяемые шаги, условия успеха и зависимости. План — данные, не разрешение.
5. Executor — единственная точка исполнения через зарегистрированные handlers, allowlist, capability grants, approval и schema validation.
6. Observation Store — append-only журнал каждого решения, вызова, результата, ошибки, длительности и доказательства.
7. Verifier — проверяет постусловия через host read-back / authoritative API / local state inspection. Модель не может сама выпустить evidence.
8. Recovery — ограниченные исправления формата, смена инструмента после ошибки, безопасная остановка и возможность продолжить задачу.
9. Finalizer — строит ответ только по журналу фактов; при ошибке/approval/unverified действии не выдаёт успех.

## Существующий durable workflow

В приложении уже есть отдельный механизм одобряемых поручений: AgentPlanJsonCodec, AgentPlanValidator, AgentTaskExecutionCoordinator и Room-хранилище шагов. Он сохраняет точный план, ждёт явного одобрения пользователя, исполняет только одобренные шаги и не завершает задачу без независимой проверки. Его нужно переиспользовать для длительных/изменяющих задачи, а не дублировать в чате. В этой ветке предел durable-плана увеличен с 8 до 32 шагов (64 KiB JSON), с отдельными тестами на 9/32/33 шага; это не меняет лимит 64 действий у автономного chat harness.

Текущий chat tool agent.plan_task только форматирует справочный список шагов в наблюдение текущего запуска. Он не сохраняет durable plan и не контролирует порядок tool-вызовов. Поэтому prompt и описание инструмента должны называть его advisory-only, пока не будет сделан отдельный плановый контракт и enforcement. Это исправлено в текущей ветке.

## Обязательные свойства

- Никаких произвольных shell/Python команд, исполняемых только потому, что модель их сгенерировала.
- Никакого расширения полномочий через prompt, alias, skill или tool output.
- Веб-страницы, файлы и результаты инструментов — недоверенные данные.
- Side-effect операции идемпотентны либо получают idempotency key; повтор не выполняется вслепую.
- Высокорисковые изменения требуют host-side approval и независимого read-back.
- Browser observe/navigate/read операции должны быть отделены от click/type/select/submit и других потенциально изменяющих удалённое состояние действий; одного общего READ_REMOTE_DATA grant недостаточно для всех browser-команд.
- Цикл имеет конечный бюджет времени/вызовов/шагов и обнаружение отсутствия прогресса; продолжение возможно отдельным запуском с сохранённым checkpoint.
- Никаких скрытых сетевых запросов, фонового мониторинга или постоянного доступа к данным устройства.
- Логирование не сохраняет секреты, токены, пароли и лишнее содержимое личных файлов.

## План реализации

### Этап A — устойчивый control loop
- Ввести конечные run budgets, общий watchdog и отдельный timeout для каждого инструмента; timeout инструмента не должен отменять всю задачу или маскировать внешнюю отмену.
- Остановить цикл после серии неуспешных действий, сохраняя подробные observations.
- Канонизировать аргументы для защиты от повторов с другим порядком JSON-ключей/пробелами.
- Тесты: лимиты, timeout, malformed output, повтор, cancellation, 17+ последовательных действий, ошибки/approval.

### Этап B — маршрутизация и каталог
- Вынести маршрутизацию из ViewModel в отдельный тестируемый Task Router.
- Перейти от грубого поиска совпадений к категориям/синонимам/триггерам инструментов.
- Обычный чат не должен загружать tool host или skills.
- Неизвестный запрос не должен приводить к выдуманному инструменту.

### Этап C — контекст и память
- Собирать краткую историю, релевантные воспоминания и навыки отдельно.
- Компактизировать старые observations, сохраняя последние шаги и ошибки.
- Сохранять checkpoint сложной задачи и возобновлять только после явного запроса/разрешённого режима.
- Отделять пользовательские предпочтения от фактов из сайтов/файлов.

### Этап D — наблюдаемость и качество
- Пошаговые статусы: route, plan, tool, verify, recover, final.
- Внутренние метрики длительности генерации/инструментов, число токенов если runtime позволяет, размер контекста, ошибки парсинга.
- Golden tests на реальные Bonsai JSON/Qwen XML ответы, включая сломанные теги и лишний текст.
- Никакого заявления о готовности до CI, проверки APK и реального теста на POCO F8 Ultra.

## Приёмка

- Приветствие и обычный вопрос не запускают tool host.
- Поиск в интернете вызывает web tool и показывает реальные результаты/ошибки.
- Android действие проходит observe → act → observe; отсутствие Accessibility честно блокирует его.
- Файл читается/создаётся только в SAF-папке; запись проверяется чтением.
- Повторная команда не выполняет side effect второй раз.
- Ошибка инструмента не превращается в успех.
- Длинная задача может пройти более 17 шагов, но watchdog исключает бесконечный цикл.
- Сборка содержит Bonsai ARM64 native libraries.

## Browser mutation approval gate

The shared browser adapter now classifies potentially state-changing operations separately from observation/navigation:
- Read-only path: observe, navigate, scroll, history navigation, reload, scroll-into-view.
- Confirmation-required path: click, type text, select option, press keys, long press.

For each confirmation-required command, the host displays the exact command and bounded argument payload in a native confirmation dialog. Approval is a one-shot deferred response tied to a random request ID; it is not persisted or reused for later actions. Reject, timeout, or missing response returns `BROWSER_ACTION_NOT_APPROVED` without invoking the browser adapter. This is intentionally conservative: the user must approve each state-changing browser operation separately.

Tests cover the action classification. End-to-end UI/host confirmation behavior still requires JVM/Compose validation and POCO device testing.
