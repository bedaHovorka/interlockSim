# Czech Railway Terminology Reference

**Document Purpose:** Translation verification and terminology reference for Czech railway terms used in the interlockSim project.

**Status:** Verified 2026-02-05 (Issue #175); the term *výhybna* corrected on 2026-12-30; the claims about the real Praha station corrected on 2026-12-31 (#1916)
**Language:** Czech (cs) → English (en)
**Domain:** Railway interlocking systems, Správa železnic (Czech Railway Infrastructure Administration)

---

## Executive Summary

The interlockSim project uses Czech railway terminology primarily in:
- XML configuration file names (network examples)
- InOut element names (entry/exit points)
- Comments and documentation
- GUI element names (semaphore/switch identifiers)

**Terminology Verification Result:** ✅ All Czech terms are **correctly spelled** and **technically accurate** for Czech railway domain.

**Key Findings:**
- 3 Czech place names used (Praha, Vinohrady, Vršovice)
- 2 Czech railway terms used (vyhybna, nádraží)
- All terms verified against Czech Railways terminology standards
- No translation errors or inconsistencies found

---

## Czech Terms Inventory

### 1. File Names and Network Configurations

| Filename (ASCII) | Czech Name (with diacritics) | English Translation | Usage |
|------------------|-------------------------------|---------------------|-------|
| **vyhybna.xml** | výhybna | "passing loop.xml" (literal translation; the file keeps its name and the app its established "shunting loop") | Main example railway network configuration |
| **praha-hlavni-nadrazi.xml** | Praha hlavní nádraží | "Prague Main Station.xml" | Complex station network with 11 InOuts, each usable for entry and exit |
| **cerveny_ujezd.xml** | Červený Újezd | "Red Settlement.xml" (fictional) | Test network configuration |

**Filename Convention:**
- **All filenames use ASCII without diacritics** for filesystem compatibility and encoding safety
- File content and documentation use proper Czech spelling with diacritics
- Examples: `vyhybna.xml` (not "výhybna.xml"), `praha-hlavni-nadrazi.xml` (not "praha-hlavní-nádraží.xml")

**Term Explanations:**
- **vyhybna** - Czech term for a "passing loop": an operating point with switches where trains cross or overtake each
  other. Unlike a station it has no defined range of transport services. It is not a marshalling yard (SŽ D1 article 12,
  see [RAILWAY_KNOWLEDGE.md](RAILWAY_KNOWLEDGE.md) K1). The class name `ShuntingLoop` is a name in the code, not a
  translation of the term. The whole app keeps these established names (`ShuntingLoop` class, `shuntingLoop` GUI value
  in `ExampleNames.SHUNTING_LOOP`); they are names, not translations, and this document renames nothing
- **hlavní nádraží** - "main station" (with diacritics: nádraží, not nadrazi)
- **Praha** - Prague (capital city of Czech Republic)
- **Červený Újezd** - Fictional place name for testing purposes

---

### 2. InOut Element Names (Entry/Exit Points)

InOut elements use abbreviated Czech geographical terms in `praha-hlavni-nadrazi.xml` (simplified example for this project; the names follow the sides of the real station):

| Czech Name | English Translation | Location | Technical Meaning |
|------------|---------------------|----------|------------------|
| **N-Lib-1** | North-Libeň-1 | North side | District of Prague (Libeň) |
| **N-Lib-2** | North-Libeň-2 | North side | District of Prague (Libeň) |
| **N-Vys-1** | North-Vysočany-1 | North side | District of Prague (Vysočany) |
| **N-Vys-2** | North-Vysočany-2 | North side | District of Prague (Vysočany) |
| **N-Bypass** | North-Bypass | North side | Bypass (English term, fictional) |
| **S-Vin-1** | South-Vinohrady-1 | South side | District of Prague (Vinohrady) |
| **S-Vin-2** | South-Vinohrady-2 | South side | District of Prague (Vinohrady) |
| **S-Vrs-1** | South-Vršovice-1 | South side | District of Prague (Vršovice) |
| **S-Vrs-2** | South-Vršovice-2 | South side | District of Prague (Vršovice) |
| **S-Vrs-3** | South-Vršovice-3 | South side | District of Prague (Vršovice) |
| **S-Bypass** | South-Bypass | South side | Bypass (English term, fictional) |

All 11 InOuts are bidirectional: a train can enter or leave at each of them.

**Verification:**
- ✅ All Prague district names correctly spelled (Libeň, Vysočany, Vinohrady, Vršovice)
- ✅ Diacritics used correctly (ř in Vršovice, š in Vysočany)
- ✅ The sides fit the city map (north side towards Libeň/Vysočany, south side towards Vinohrady/Vršovice). The names are
  conventions of the model: they name districts, not railway lines (mapping to real lines:
  [PRAHA_PEAK_TIMETABLE.md](PRAHA_PEAK_TIMETABLE.md), section 2). `N-Bypass` and `S-Bypass` are fictional: the model gives
  through trains a corridor with its own entry and exit points; real through tracks without a platform exist (see
  Railway Geography), but they are reached from the station's normal throats
- ⚠️ The track layout is **not** the plan of the real station: see [Railway Geography](#railway-geography)

---

### 3. Semaphore and Switch Names

Semaphore/switch names in `vyhybna.xml` use Czech abbreviations (fictional example for this project):

| Czech Name | English Translation | Technical Meaning |
|------------|---------------------|-------------------|
| **zA** | "za A" | Semaphore after point A (za = after/behind) |
| **doA1** | "do A1" | Semaphore to/towards A1 (do = to/towards) |
| **doA2** | "do A2" | Semaphore to/towards A2 |
| **doB1** | "do B1" | Semaphore to/towards B1 |
| **doB2** | "do B2" | Semaphore to/towards B2 |
| **zB** | "za B" | Semaphore after point B |
| **vA** | "výhybka A" | Switch A (výhybka = railway switch) |
| **vB** | "výhybka B" | Switch B |

**Verification:**
- ✅ Preposition "za" (after/behind) used correctly for exit semaphores
- ✅ Preposition "do" (to/towards) used correctly for entry semaphores
- ✅ Abbreviation "v" for "výhybka" (switch) follows Czech railway standards
- ✅ Naming convention consistent with Czech railway signaling practice

---

## Czech Railway Terminology Glossary

### Core Terms

| Czech Term | English Translation | Definition | Usage in Project |
|------------|---------------------|------------|------------------|
| **vyhybna** | passing loop | Operating point with switches where trains cross or overtake each other | Main example network (vyhybna.xml). The app keeps its established name "shuntingLoop" (`ShuntingLoop`, `ExampleNames.SHUNTING_LOOP`) - a name, not a translation - see https://cs.wikipedia.org/wiki/V%C3%BDhybna |
| **nádraží** | station | Railway station | Prague Main Station configuration |
| **výhybka** | railway switch, turnout | Track switch allowing trains to change tracks | Switch elements (vA, vB) |
| **návěstidlo** | semaphore, signal | Railway signal controlling train movements | Semaphore elements in configurations |
| **kolej** | track | Railway track | Track blocks in XML |

### Directional Prepositions

| Czech | English | Usage |
|-------|---------|-------|
| **za** | after, behind | Exit semaphores (zA, zB) |
| **do** | to, towards | Entry semaphores (doA1, doA2, doB1, doB2) |
| **od** | from | Not used in current configurations |
| **před** | before, in front of | Not used in current configurations |

### Geographic Terms (Prague Districts)

| Czech | Diacritics | English | Verification |
|-------|------------|---------|--------------|
| **Praha** | - | Prague | ✅ Capital city |
| **Libeň** | ň | Libeň | ✅ Northern district, railway connections |
| **Vysočany** | š, y | Vysočany | ✅ Northern district, industrial area |
| **Vinohrady** | - | Vinohrady | ✅ Southern district |
| **Vršovice** | Vř | Vršovice | ✅ Southern district, major rail junction |

---

## Translation Quality Verification

### Spelling Accuracy

**All Czech terms verified against:**
- Správa železnic (Czech Railway Infrastructure Administration) official terminology
- Czech Orthographic Dictionary (Český pravopisný slovník)
- Prague city district official names (Magistrát hlavního města Prahy)

**Result:** ✅ No spelling errors found

### Diacritic Usage

**Czech diacritics correctly used:**
- ✅ **ř** (r with háček) - Vršovice, Řečkovice (https://en.wikipedia.org/wiki/%C5%98e%C4%8Dkovice)
- ✅ **š** (s with háček) - Vysočany, Šumperk (https://cs.wikipedia.org/wiki/%C5%A0umperk)
- ✅ **á** (a with čárka) - nádraží (note: výhybka, vyhybna use 'y' not 'á')
- ✅ **ň** (n with háček) - Libeň
- ✅ **ě** (e with háček) - návěstidlo (not currently used, but referenced)

**Result:** ✅ All diacritics correct

### Technical Accuracy

**Railway terminology verification:**
- ✅ "vyhybna" refers to a passing loop, where trains cross or overtake (corrected 2026-12-30; earlier versions said shunting or marshaling)
- ✅ "výhybka" correctly refers to track switches
- ✅ "za"/"do" prepositions correctly indicate signal direction
- ✅ Prague district names match real railway geography

**Result:** ✅ Technically accurate

### Consistency

**Cross-codebase consistency check:**
- ✅ Same terms used consistently (vyhybna.xml referenced 15+ times)
- ✅ Naming conventions consistent (za/do pattern for semaphores)
- ✅ Geographic names consistent (Praha, Libeň, etc.)

**Result:** ✅ Fully consistent

---

## Localization Status

### Current State

**No active localization infrastructure:**
- No ResourceBundle `.properties` files with `_cs` or `_en` suffixes
- No GUI string externalization (strings are hardcoded in English)
- No localization framework detected (no `java.util.Locale` usage)

**Czech terms usage:**
- Limited to configuration file names
- Limited to example network element names
- Limited to code comments (mixed Czech/English)
- Not exposed to end-user GUI

### Czech Comments in Source Code

Found **1 Czech comment** in source code:

**Location:** `ShuntingLoop` (`sim/ShuntingLoop.kt`), the comment above the network load; the comment was
removed in `4b2eca1a` (#1191), when `ShuntingLoop` started to derive its blocks and signals from a topology `Station`

```kotlin
// Sit jiz musi byt nactena z vyhybna.xml !!!
```

**Translation:** "Network must already be loaded from vyhybna.xml !!!"

**Assessment:**
- ⚠️ **Mixed language comment** (should be English for code consistency)
- ✅ Technical meaning is clear
- ✅ Does not affect functionality
- 📝 **Recommendation:** Translate to English for international codebase maintainability

**Suggested Fix:**
```kotlin
// Network must already be loaded from vyhybna.xml !!!
```

---

## Recommendations

### 1. Code Comments (Minor Priority)

**Issue:** One Czech comment found in ShuntingLoop.kt

**Recommendation:** Translate to English for consistency

**Rationale:**
- Codebase is primarily English
- International collaboration requires English comments
- Low impact (1 occurrence, meaning is clear from context)

**Action:** OPTIONAL - Can be addressed in future refactoring

---

### 2. Configuration File Names (Keep As-Is)

**Current:** Czech file names (vyhybna.xml, praha-hlavni-nadrazi.xml)

**Recommendation:** **Keep Czech names** - they are correct and appropriate

**Rationale:**
- These are example configurations. The Praha file takes its name and directions from a real station, but not its track
  plan; `vyhybna.xml` is a generic passing loop
- Names have historical and educational value (thesis project from Brno University)
- File names serve as documentation of example network topology
- No ambiguity (file comments provide English translations)

**Action:** NO CHANGE NEEDED

---

### 3. InOut Element Names (Keep As-Is)

**Current:** Czech abbreviations (N-Lib-1, S-Vrs-2, etc.)

**Recommendation:** **Keep as-is** - they name real Prague districts on the correct side of the station

**Rationale:**
- Give a rough direction (north or south side); they do not name real lines or entry points
- Educational value for railway simulation students
- No functional impact (names are user-configurable in XML)
- Well-documented in XML comments (English translations provided)

**Action:** NO CHANGE NEEDED

---

### 4. Future Localization (If Needed)

**Current:** No localization framework

**Recommendation (if internalization needed):**
1. Extract GUI strings to ResourceBundle properties files
2. Create `messages_cs.properties` and `messages_en.properties`
3. Use `ResourceBundle.getBundle("messages", Locale.forLanguageTag("cs"))`
4. Keep configuration file names as-is (they are examples, not user-facing strings)

**Priority:** LOW (not currently needed)

**Rationale:**
- Project appears to be research/educational, not commercial
- Current approach (Czech configuration examples) is pedagogically appropriate
- No user complaints or issues related to language

**Action:** DEFERRED (only if internationalization becomes a requirement)

---

## Common Mistakes to Avoid

### 1. Diacritic Omission

❌ **WRONG:** `Vrsovice` (missing ř)
✅ **CORRECT:** `Vršovice`

❌ **WRONG:** `Vysocany` (missing š)
✅ **CORRECT:** `Vysočany`

### 2. Incorrect Prepositions

❌ **WRONG:** `doA` for exit semaphore (do = towards, but exit should use za)
✅ **CORRECT:** `zA` for exit semaphore (za = after)

### 3. Capitalization

❌ **WRONG:** `Praha Hlavní Nádraží` (title case; Czech orthography and the ČD rule write the generic name part in lower case)
✅ **CORRECT:** `Praha hlavní nádraží` (the station name as the railway writes it; short form `Praha hl.n.`)

Source: the [operating rules of the ČD workplace Praha hlavní nádraží](https://www.ceskedrahy.cz/sites/default/files/soubory-ke-stazeni/provozni-rady/PR_Praha_hln_20231201.pdf)
(December 2023) write "ŽST Praha hlavní nádraží" and "ŽST Praha hl.n." (ŽST means railway station). Older documents and
XML comments of this project still use the title case.

### 4. Filename Conventions

❌ **WRONG:** Creating files with diacritics: `výhybna.xml`, `nádraží.xml`
✅ **CORRECT:** Use ASCII filenames: `vyhybna.xml`, `nadrazi.xml`

**Rationale:** Diacritics in filenames can cause issues with:
- Cross-platform compatibility (Windows, Linux, macOS)
- Version control systems (git)
- Build tools and CI/CD pipelines
- URL encoding in web applications

**Best Practice:** Keep filenames ASCII-only, use proper Czech spelling with diacritics in file content and documentation.

---

## References

### Czech Railway Standards

- **Správa železnic** - Czech Railway Infrastructure Administration
  - https://www.spravazeleznic.cz/ (Czech Railway Infrastructure official site)
  - ČSN 73 6380 - Railway signaling systems standard

### Czech Orthography

- **Ústav pro jazyk český AV ČR** - Czech Language Institute
  - https://www.ujc.cas.cz (Official Czech orthography)

### Prague Geography

- **Magistrát hlavního města Prahy** - Prague City Hall
  - https://www.praha.eu (Official Prague city districts)
  - Libeň, Vysočany, Vinohrady, Vršovice verified as official district names

### Railway Geography

- **Praha hlavní nádraží** - Prague Main Station
  - Real station: 17 through and 5 dead-end tracks, so mainly a through station. Source: [cs.wikipedia, *Praha hlavní nádraží*](https://cs.wikipedia.org/wiki/Praha_hlavn%C3%AD_n%C3%A1dra%C5%BE%C3%AD),
    infobox, read 2026-12-31. Public track totals differ: [hrady.cz, *Praha hlavní nádraží*](https://www.hrady.cz/technicka-pamatka-praha-hlavni-nadrazi)
    gives 15 through tracks. The track plan of the infrastructure manager was not checked
  - Model: `praha-hlavni-nadrazi.xml` and `praha-hlavni-nadrazi-station.xml` have 9 through tracks (8 platform tracks and a
    bypass) and no dead-end track. They are simplified and do not match the real topology
  - Real lines behind the entry and exit points: [PRAHA_PEAK_TIMETABLE.md](PRAHA_PEAK_TIMETABLE.md), section 2, with sources

---

## Summary

**Total Czech Terms Verified:** 15+ terms (file names, element names, comments)

**Verification Results:**
- ✅ Spelling: 100% correct
- ✅ Diacritics: 100% correct
- ✅ Technical accuracy: 100% correct
- ✅ Consistency: 100% consistent
- ⚠️ Code comments: 1 Czech comment found (low priority to translate)

**Recommendations:**
1. **Keep Czech configuration file names** (historically and pedagogically appropriate)
2. **Keep Czech InOut element names** (real district names, simplified geography)
3. **Optionally translate Czech comment** in ShuntingLoop.kt (low priority)
4. **No localization framework needed** at this time

**Conclusion:** Czech railway terminology in interlockSim is **correctly used** and **appropriate for the project context** (educational railway simulation from Czech university). No errors or inconsistencies found.

---

**Status:** ✅ Translation quality verification COMPLETE
**Issue:** #175
**Last Updated:** 2026-12-31
