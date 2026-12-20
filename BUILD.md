# AnyWaySkyWars

Сборка: `mvn clean package` -> `target/AnyWaySkyWars.jar` в папку `plugins/` сервера.
Или через GitHub Actions (см. .github/workflows/build.yml).

Целевая версия: Spigot/Paper 1.20.x.

## Быстрая настройка арены
1. `/sw setlobby` - лобби ожидания
2. Встаньте на блок каждого острова: `/sw spawn add` (вокруг будет стеклянная клетка)
3. Сундуки: `/sw chest scan 100` (найдёт все сундуки вокруг, острова - по близости к спавну)
   или вручную: наведитесь на сундук -> `/sw chest add island|mid`
4. НПС: `/sw npc join` (вход в игру), `/sw npc kit` (выбор набора)
5. `/sw status` - проверка
