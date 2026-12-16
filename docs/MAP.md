# מפה – סדר לי (v2)

אפליקציית אנדרואיד: מסך WebView שמריץ את `index.html`, וחלק "טבעי" קטן ב-Kotlin שמדבר עם הגלריה.
בנייה: כל push ל-`main` → GitHub Actions → release עם `seder-li.apk`.
קישור התקנה קבוע: https://github.com/ANANEL8351/seder-li/releases/latest/download/seder-li.apk
**לפני כל push: `git pull`** (ה-CI מוסיף את `app/release.p12` בריצה הראשונה).

## קבצים
| קובץ | מה יש בו |
|---|---|
| `app/src/main/java/com/hananel/sederli/MainActivity.kt` | הכל בצד הטלפון: הרשאות, סריקה, ניתוח, הזזה, ביטול, פח |
| `app/src/main/assets/index.html` | כל המסכים, העיצוב והלוגיקה (קובץ אחד) |
| `app/src/main/assets/fonts/` | Rubik רגיל ומודגש |
| `app/build.gradle.kts` | גרסה (`versionName 2.0.<run>`), חתימה |
| `.github/workflows/build.yml` | בנייה ופרסום release |

## MainActivity.kt – הגשר `Android.*`
- `scan()` → JSON של כל התמונות והסרטונים: `id v n s d b p w h du(משך) f(מועדף)`
- `analyze(ids)` → ברקע. לכל תמונה: `h` (dHash), `bl` (חדות), `lu` (בהירות ממוצעת), `sd` (פיזור בהירות), `l` (תוויות ML Kit). שמור ב-`filesDir/analysis.json`. רשומות ישנות בלי `lu` מחושבות מחדש. קורא ל-`onAnalyzed(batch,done,total)` ו-`onAnalyzeDone()`
- `move([{id,a}])` → אישור מערכת → `RELATIVE_PATH = Pictures/סדר לי/<a>/`. לפני ההזזה שומר את המקום המקורי ב-`filesDir/moves.json`. → `onMoved(ok,n)`
- `moved()` → התוכן של `moves.json` (id → מקום מקורי)
- `undoMove([{id,to}])` → אישור מערכת → מחזיר. אם אי אפשר לכתוב למקום המקורי (למשל תיקיית וואטסאפ), שם ב-`Pictures/<שם התיקייה>/`. → `onUndone(ok,[{id,p}])`
- `trash([ids])` → `createTrashRequest` (פח של 30 יום) → `onTrashed(ok,ids)`
- `haptic()`, `stop()`, `hasPermission()`, `requestPermission()` → `onPermission(ok)`
- תמונות קטנות: `https://appassets.androidplatform.net/thumb/<id>` או `<id>-1080`

## index.html – לפי סדר בקובץ
- **CSS**: צבעי ערכת "חם ומאופק" ב-`:root`. רק צבע הדגשה אחד (`--acc`), אדום מחיקה (`--del`)
- **מסכים**: `#perm`, `#home` (כדור עדין + כמה אפשר לפנות), `#clean`, `#sort`, `#album`, `#viewer`, `#sheet`
- **`T`** – כל הספים (טשטוש, חושך, בהירות, סרטון כבד/קצר, ימים לצילום מסך ישן). **לכאן נוגעים כשצריך לכוונן**
- **`L`, `ALB`, `albumFor()`** – מילון תוויות → 19 אלבומים. צילומי מסך מתחלקים לפי שם האפליקציה שבשם הקובץ (`SHOT`)
- **`CAT`, `compute()`** – קטגוריות הניקוי והסיבה לכל פריט (`R[id] = {k, why, keep, fam}`). כפולות ורצף = משפחות (`FAM`), הכי חדה מסומנת "נשארת"
- **`protectedItem()`** – מועדפות ותקריבים של אנשים אף פעם לא מסומנים מראש
- **`kept`** – מה שהמשתמש ביטל סימון. נשמר ב-localStorage, לא יסומן שוב
- **`Grid()`** – רשת גלריה וירטואלית: גדלים מחושבים בפיקסלים (בלי aspect-ratio), כותרת חודש נדבקת, צביטה 3/4/5 עמודות, לחיצה ארוכה = מסך מלא. רק השורות שעל המסך קיימות בדף
- **ניקוי**: `openClean`, `cShow`, `renderStacks` (לפי חודש), `renderSwipe` (אחת אחת: ימינה משאיר, שמאלה לפח), `openViewer` (השוואה זו לצד זו לכפולות)
- **אלבומים**: `openSort`, `renderAlbums`, `openAlbum`, `askUndo`, `guessHome` (מקום משוער לתמונות שסודרו ב-v1, לפני שנשמר מקום מקורי)
- **פעולות**: `doMove`, `doUndo`, `doTrash` בחבילות של 500 → `onMoved`/`onUndone`/`onTrashed` → `afterQ`
- **MOCK** – כשאין `window.Android` (בדפדפן): 7,000 פריטים מדומים (`?n=` משנה כמות). בודקים ברוחב 375×812

## אישור כפול
כל מחיקה או הזזה: גיליון באפליקציה → חלון האישור של אנדרואיד. מחיקה = פח של 30 יום.
