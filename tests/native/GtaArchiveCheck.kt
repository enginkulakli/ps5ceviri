package expo.modules.ps5translator.core

fun main() {
  val en = "Follow the lantern east."
  val rows = listOf(en to "Feneri doğuya doğru takip et.")
  check(GtaMatch.select("Follow the Iantern east.",rows) == rows[0].second)
  check(GtaMatch.select("Follow the Iantern east.",rows + ("Follow the iantern east!" to "Farklı.")) == null)
  check(GtaMatch.select("Follow the lantern west.",rows) == null)
  check(GtaMatch.select("Do not follow the lantern east.",rows) == null)
  check(GtaMatch.select("Bring 21 silver coins.",listOf("Bring 22 silver coins." to "22 gümüş getir.")) == null)
  check(GtaMatch.select("Wait!",listOf("Wait." to "Bekle.")) == null)
  println("GTA guards OK")
  var exact = 0
  var noisy = 0
  var hits = 0
  var wrong = 0
  val rowsByKey = generateSequence(::readLine).map { it.split('\t') }.toList()
  for (row in rowsByKey) {
    val (source, tr, key) = row
    if (TranslationQuality.usable(source,tr)) exact++
    if (source.length < 15 || source.any(Char::isDigit) || 'l' !in source) continue
    val ocr = source.replaceFirst('l','I')
    noisy++
    if (row[3] != "1") continue
    val hit = GtaMatch.select(ocr,listOf(source to tr))
    if (hit == tr && key == GtaMatch.visual(ocr)) hits++ else if (hit != null && hit != tr) wrong++
  }
  println("rows=${rowsByKey.size} exact=$exact synthetic=$noisy matches=$hits wrong=$wrong")
}
