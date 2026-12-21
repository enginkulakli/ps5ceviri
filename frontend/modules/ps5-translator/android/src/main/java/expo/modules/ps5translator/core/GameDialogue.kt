package expo.modules.ps5translator.core

/** Only complete utterances. Never match an idiom inside a longer, possibly negated line. */
internal object GameDialogue {
  private val speaker = Regex("""^([\p{Lu}][\p{L}'-]*(?: [\p{Lu}][\p{L}'-]*){0,2}:\s+)(.+)$""")
  private val errors = Regex("""\b(l'm|l'll|l've|y0u|d0n't|c0me|r1ght|f0llow|he1p|Iet's|Iook|l can't|l don't)\b""")
  private val lines = mapOf(
    "break a leg" to "Bol şans", "spill the beans" to "Dökül bakalım",
    "cut it out" to "Kes şunu", "cut the crap" to "Boş yapma",
    "give me a break" to "Hadi oradan", "are you kidding me" to "Dalga mı geçiyorsun",
    "you've got to be kidding me" to "Şaka yapıyor olmalısın",
    "i've got your back" to "Arkanı kollarım", "watch your back" to "Arkayı kolla",
    "cover me" to "Beni kolla", "i'm on it" to "Ben hallederim",
    "hang in there" to "Biraz daha dayan", "hold your horses" to "Acele etme",
    "keep your cool" to "Sakinliğini koru", "stay put" to "Kıpırdama",
    "get a grip" to "Kendine gel", "suit yourself" to "Sen bilirsin",
    "my bad" to "Benim hatam", "no sweat" to "Sorun yok",
    "fat chance" to "Çok beklersin", "yeah right" to "Tabii canım",
    "nice try" to "İyi denemeydi", "piece of cake" to "Çocuk oyuncağı",
    "what the hell" to "Bu ne lan", "oh crap" to "Hay aksi",
    "damn it" to "Kahretsin", "back off" to "Geri çekil",
    "we're screwed" to "Hapı yuttuk", "we're toast" to "İşimiz bitti",
    "it's a setup" to "Bu bir tuzak", "the coast is clear" to "Ortalık temiz",
    "let's hit the road" to "Hadi yola çıkalım", "let's call it a day" to "Bugünlük bu kadar",
    "i'm all ears" to "Can kulağıyla dinliyorum", "out of ammo" to "Mermi bitti",
    "i'm out of ammo" to "Mermim bitti", "i'm out of fuel" to "Yakıtım bitti",
    "checkpoint reached" to "Kontrol noktasına ulaşıldı", "quest completed" to "Görev tamamlandı",
    "level up" to "Seviye atladın", "inventory full" to "Envanter dolu",
    "fast travel" to "Hızlı seyahat", "skill points" to "Yetenek puanı",
    "save game" to "Oyunu kaydet", "load game" to "Oyunu yükle",
    "game over" to "Oyun bitti", "respawn" to "Yeniden doğ",
    "side quest" to "Yan görev", "quick save" to "Hızlı kaydet",
    "don't push your luck" to "Şansını zorlama", "you owe me one" to "Bana bir iyilik borçlusun"
  )

  // Only these whole lines need fresh offline archive entries after build 24.
  private val street = mapOf(
    "you gotta be kidding me" to "Dalga geçiyor olmalısın",
    "you're pulling my leg" to "Benimle kafa buluyorsun",
    "are you messing with me" to "Benimle kafa mı buluyorsun",
    "you've gotta be shitting me" to "Hadi lan, dalga mı geçiyorsun",
    "get your ass over here" to "Kıçını kaldır da buraya gel",
    "what the fuck is going on" to "Ne bok dönüyor burada",
    "we're in deep shit" to "Fena sıçtık",
    "no shit, sherlock" to "Vay be Sherlock, nasıl da bildin",
    "keep a low profile" to "Göze batma",
    "lose the cops" to "Polisleri atlat",
    "the cops are on our tail" to "Polisler peşimizde",
    "floor it" to "Gazı kökle",
    "step on it" to "Bas gaza",
    "shake them off" to "Peşindekileri atlat",
    "get to the getaway car" to "Kaçış arabasına git",
    "i'm out of cash" to "Param bitti"
  )

  fun needsFreshOfflineEntry(raw: String): Boolean {
    val body = speaker.matchEntire(raw)?.groupValues?.get(2) ?: raw
    return repair(body).trimEnd('.', '!', '?', '…').lowercase() in street
  }

  fun repair(raw: String) = errors.replace(cleanOcr(raw)) { match ->
    val word = match.value
    when {
      word.startsWith("l'") || word.startsWith("l ") -> "I" + word.drop(1)
      word.startsWith("I") -> "l" + word.drop(1)
      word == "he1p" -> "help"
      else -> word.replace('0','o').replace('1','i')
    }
  }

  fun parts(raw: String, glossary: GameGlossary): List<TextPart> {
    val original = glossary.split(raw)
    if (original.any { it.protected }) return original
    val match = speaker.matchEntire(raw)
    val body = repair(match?.groupValues?.get(2) ?: raw)
    return if (match == null) listOf(TextPart(body, false))
    else listOf(TextPart(match.groupValues[1], true), TextPart(body, false))
  }

  fun polish(source: String, output: String): String {
    if (output.isBlank()) return output
    val key = source.trimEnd('.', '!', '?', '…')
    val normalized = key.lowercase()
    val tr = street[normalized] ?: lines[normalized] ?: return output
    return tr + source.drop(key.length)
  }
}

/** Resolve only explicit, recent resource cues before cache lookup. Never transmit history. */
internal class DialogueWindow {
  private var cue = ""
  private var at = 0L
  private var last = ""
  private var resolved = ""
  private val ammo = Regex("""\b(ammo|bullets|magazines)\b""")
  private val fuel = Regex("""\b(fuel|gasoline|petrol)\b""")
  private val cash = Regex("""\b(cash|money|dollars)\b""")
  fun read(raw: String, now: Long): String {
    if (raw == last && now - atLine <= 2000L) { atLine = now; return resolved }
    last = raw
    atLine = now
    val body = GameDialogue.repair(raw).trimEnd('.', '!', '?')
    val text = body.lowercase()
    resolved = if (text == "i'm out" && cue.isNotEmpty() && now - at in 0..7000)
      "I'm out of " + cue + raw.takeLastWhile { it in ".!?" } else raw
    val a = ammo.containsMatchIn(text)
    val f = fuel.containsMatchIn(text)
    val c = cash.containsMatchIn(text)
    cue = when {
      a && !f && !c -> "ammo"
      f && !a && !c -> "fuel"
      c && !a && !f -> "cash"
      else -> ""
    }
    at = now
    return resolved
  }
  private var atLine = 0L
}
