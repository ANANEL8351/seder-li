# מפה – סדר לי (v3)

אפליקציית אנדרואיד (11 ומעלה): מסך WebView שמריץ את `index.html`, וחלק "טבעי" ב-Kotlin שמדבר עם הגלריה.
בנייה: push ל-`dev` = בנייה לבדיקה בלבד. push ל-`main` = בנייה + release עם `seder-li.apk` (תגית `v<run>`).
קישור התקנה קבוע: https://github.com/ANANEL8351/seder-li/releases/latest/download/seder-li.apk
**לפני כל push: `git pull`** (ה-CI מוסיף את `app/release.p12` בריצה הראשונה ב-main).
התוכנית המלאה של v3: `docs/PLAN-v3.md`. קוד הפעלה בוטל לבקשת חננאל: האפליקציה חופשית להעברה.

## קבצים
| קובץ | מה יש בו |
|---|---|
| `MainActivity.kt` | הגשר: הרשאות, סריקה, ניתוח, הזזה, ביטול, פח, שחזור, מחיקה לתמיד, אחסון, עדכונים, הגדרות |
| `Compressor.kt` | כיווץ סרטונים (Media3 Transformer), אחד אחרי השני |
| `ScanWorker.kt` | תזכורת חודשית: ראשון 9–13, לא בחג, רק התראה |
| `app/src/main/assets/index.html` | כל המסכים, העיצוב והלוגיקה (קובץ אחד) |
| `app/build.gradle.kts` | גרסה `3.0.<run>`, `versionCode = run` (משמש לבדיקת עדכון) |
| `.github/workflows/build.yml` | בנייה; release רק מ-main |

## הגשר `Android.*`
- תמונות: `scan()` (`id v n s d b p w h du f`), `analyze(ids)` → `onAnalyzed/onAnalyzeDone` (`h bl lu sd l`, שמור ב-`analysis.json`)
- הזזה: `move`, `moved`, `undoMove` → `onMoved/onUndone`. מקום מקורי ב-`moves.json`
- פח: `trash(ids)` → `onTrashed`; `trashed()` (מה שבפח, עם `x` = תאריך פקיעה); `restore(ids)` → `onRestored`; `purge(ids)` → `onPurged`
- סרטונים: `compress(ids)` → `onCompressProgress(k,n,pct)` → `onCompressed([{id,nid,b,a}|{id,skip}|{id,err}])`; `cancelCompress()`; `play(id)`
- כללי: `storage()` `{total,free}`, `setZoom(pct)`, `remind()/setRemind(b)`, `canNotify()/askNotify()` → `onNotif`, `version()` `{code,name}`, `checkUpdate()` → `onUpdate(n)`, `openUrl`, `haptic`
- תמונות קטנות: `https://appassets.androidplatform.net/thumb/<id>` או `<id>-1080`

## index.html – לפי סדר בקובץ
- **מסכים**: `#onb` (3 שקופיות + שם + תזכורת), `#perm`, `#home` (כדור + מד + נקה לי), `#guide` (נקה לי שלב-שלב + סיכום), `#clean` (כל הקטגוריות), `#more`, `#bin`, `#sort`, `#album`, `#done` (המד יורד), `#viewer`, `#sheet`, `#prog` (כיווץ)
- **`T`** – כל הספים. **לכאן נוגעים כשצריך לכוונן**
- **`L`, `ALB`, `albumFor()`** – תוויות → 19 אלבומים. `SHOT` – סוג צילום מסך לפי שם האפליקציה
- **`APPS`** – וואטסאפ, טלגרם, פייסבוק, אינסטגרם, הורדות. **`AI_NAME`, `AI_DIMS`** – זיהוי סדרות של תמונות AI
- **`compute()`** – לכל פריט סיבה אחת: `R[id] = {k, why, pre, keep?, fam?}`. סדר: כפולות → רצף → סדרות → סרטונים → טעות/טשטוש/חושך/בהירות → צילומי מסך → ברכות → אפליקציות. מסמכים חשובים (`isImportant`) לא נכנסים בכלל
- **הגנות**: `pre=false` למועדפות, תקריבים של אנשים, 7 ימים אחרונים, סדרות מ-14 ימים, אפליקציות עם אנשים. הן מופיעות בקבוצה "כדאי שתסתכל בעצמך"
- **"נשארת"** (`keep`) לא מופיעה ברשת בכלל, רק בהשוואה בלחיצה ארוכה
- **`kept`**, **`binIds`** – localStorage: מה שהמשתמש ביטל, ומה שנמחק דרך האפליקציה (לפח שלה)
- **`Grid(host,o)`** – רשת וירטואלית. `g.set([{key,title,note?,ids}], sel)`. `byMonth(ids)` בונה קבוצות לפי חודש
- **נקה לי**: `openGuide` (שלבים מהכבד לקל), `guideStep`, `gFoot` (הבא/דלג/כווץ), `guideSummary` → `askTrash` → `afterQ` → `showDone`
- **קטגוריות**: `openClean`, `cShow`, `renderStacks`, `renderSwipe` + `swUndo` (היסטוריה)
- **כיווץ**: `compressFlow` → סרטון דוגמה → `sampleDone` (לפני/אחרי) → `compressDone` → מקוריים לפח
- **פח**: `refreshBin`, `openBin`, `askPurge`. **מד**: `setGauge(el, 0..1, label)`
- **MOCK** – בלי `window.Android`: 7,000 פריטים מדומים (`?n=`). בודקים ברוחב 375×812

## אישור כפול
כל מחיקה, הזזה, שחזור או מחיקה לתמיד: גיליון באפליקציה → חלון האישור של אנדרואיד. מחיקה = פח של 30 יום.
אנדרואיד לא מפנה מקום עד שהפח מתרוקן – לכן המד מראה "כשהפח יתרוקן" ויש "רוצה את המקום כבר עכשיו".
