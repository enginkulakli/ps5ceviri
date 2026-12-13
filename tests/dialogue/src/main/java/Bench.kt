package bench.dialogue

import android.app.Activity
import android.util.Log
import android.os.Bundle
import expo.modules.ps5translator.core.*
import com.google.mlkit.nl.translate.*
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import java.util.concurrent.TimeUnit

class Bench : Activity() {
  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    Thread {
      try {
        val client = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage("en").setTargetLanguage("tr").build())
        Tasks.await(client.downloadModelIfNeeded(DownloadConditions.Builder().build()), 200, TimeUnit.SECONDS)
        fun translate(s: String) = Tasks.await(client.translate(s), 20, TimeUnit.SECONDS)
        translate("Ready")
        val glossary = GameGlossary(emptyList())
        val rows = assets.open("dialogues.txt").bufferedReader().readLines()
        check(rows.map { it.substringBefore('|') }.distinct().size == 200)
        filesDir.resolve("result.tsv").printWriter().use { out ->
          rows.forEachIndexed { i, row ->
            val (src, ref) = row.split('|')
            for (mode in listOf(i%2, 1-i%2)) {
              val start = System.nanoTime()
              val result = if (mode == 0) translate(src) else GameDialogue.parts(src, glossary).joinToString("") {
                if (it.protected) it.text else GameDialogue.polish(it.text, translate(it.text))
              }
              val us = (System.nanoTime()-start)/1000
              out.println(listOf(i,mode,src,ref,result.replace('\n',' ').replace('\t',' '),us).joinToString("\t"))
            }
          }
        }
        client.close()
        Log.i("QualityBench","DONE")
      } catch (e: Exception) { Log.e("QualityBench","FAILED",e) }
    }.start()
  }
}
