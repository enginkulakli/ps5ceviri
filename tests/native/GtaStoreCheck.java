import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.net.*;
import org.json.JSONObject;
import java.util.zip.*;

// Run in app_process against the installed release. No app data or API credentials.
public final class GtaStoreCheck {
  static final String PKG = "expo.modules.ps5translator.";
  static int requests;
  static void require(boolean ok) { if (!ok) throw new AssertionError(); }
  static String translate(Object store, Object session, String en) throws Exception {
    Class<?> cls = store.getClass(), stats = session.getClass();
    String hit = (String) cls.getMethod("find",String.class).invoke(store,en);
    if (hit != null) {
      Object result=cls.getMethod("lookup",String.class).invoke(store,en);
      String kind=(String)result.getClass().getMethod("getKind").invoke(result);
      stats.getMethod(kind.equals("learned")?"learnedHit":"hit").invoke(session);
      return hit;
    }
    requests++;
    Class<?> codec = Class.forName(PKG+"GoogleCloudTranslationKt");
    byte[] body = (byte[]) codec.getMethod("cloudRequest",List.class).invoke(null, Collections.singletonList(en));
    HttpURLConnection conn = (HttpURLConnection)new URL("http://127.0.0.1:17827/translate").openConnection();
    conn.setDoOutput(true);
    conn.setConnectTimeout(5000);
    conn.setReadTimeout(5000);
    try(OutputStream out=conn.getOutputStream()){out.write(body);}
    stats.getMethod("request",Boolean.TYPE,Integer.TYPE).invoke(session,false,1);
    require(conn.getResponseCode()==200);
    String response;
    try (Scanner sc=new Scanner(conn.getInputStream(),"UTF-8")) { response=sc.useDelimiter("\\A").next(); }
    String tr=(String)((List<?>)codec.getMethod("cloudResponse",String.class,int.class).invoke(null,response,1)).get(0);
    stats.getMethod("translated").invoke(session);
    cls.getMethod("save",String.class,String.class,stats).invoke(store,en,tr,session);
    return tr;
  }
  public static void main(String[] args) throws Exception {
    File base=new File(args[0],"seed.sqlite"), extra=new File(args[0],"learned.sqlite");
    try(ZipFile apk=new ZipFile(args[1]); FileOutputStream out=new FileOutputStream(base)) {
      Vector<InputStream> parts=new Vector<>();
      for(int i=0;i<28;i++) parts.add(apk.getInputStream(apk.getEntry(String.format(Locale.ROOT,"assets/gta/%02d.bin",i))));
      try(GZIPInputStream in=new GZIPInputStream(new SequenceInputStream(parts.elements()))) {
        byte[] buf=new byte[65536]; int n;
        while((n=in.read(buf))!=-1) out.write(buf,0,n);
      }
    }
    try(ZipFile apk=new ZipFile(args[1])) {
      for (String name : new String[]{"gta28.gz","gta28.bits"}) {
        try(InputStream raw=apk.getInputStream(apk.getEntry("assets/"+name));
            InputStream in=name.endsWith(".gz")?new GZIPInputStream(raw):raw;
            FileOutputStream out=new FileOutputStream(new File(args[0],name.replace(".gz",".sqlite")))) {
          byte[] buffer=new byte[65536]; int n;
          while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
        }
      }
    }
    Class<?> cls=Class.forName(PKG+"GtaStore"), stats=Class.forName(PKG+"GtaSession");
    Constructor<?> ctor=cls.getConstructor(File.class,File.class);
    Object store=ctor.newInstance(base,extra), session=stats.getConstructor().newInstance();
    Method counts=cls.getMethod("counts"), find=cls.getMethod("find",String.class);
    require("Sanırım lüks bir sahil evi.".equals(find.invoke(store,"Think it's a fancy waterfront one.")));
    require("Tamam, ev Vela Rota Drive üzerinde.".equals(find.invoke(store,"Alright, the house's off Vela Rota Drive.")));
    require("Lucia: Skoru ben tutacağım. Hiç baskı yok.".equals(find.invoke(store,"Lucia: I'll keep score. No pressure.")));
    require("Bunu halledebilir misin?".equals(find.invoke(store,"You got this?")));
    JSONObject start=new JSONObject((String)counts.invoke(store));
    require(start.getInt("base")==115891 && start.getInt("added")==0);
    String known="Signal is beeping near this fishing spot.", novel="The crimson lighthouse test 82749 is ready.";
    require(translate(store,session,known).startsWith("Balık") && requests==0);
    String tr=translate(store,session,novel);
    require(tr.equals("Kırmızı deniz feneri testi 82749 hazır.") && requests==1);
    cls.getMethod("save",String.class,String.class,stats).invoke(store,"  "+novel,tr,session);
    ((Closeable)store).close();
    store=ctor.newInstance(base,extra);
    require(translate(store,session,novel).equals(tr) && requests==1);
    JSONObject end=new JSONObject((String)counts.invoke(store));
    JSONObject live=new JSONObject((String)stats.getMethod("snapshot").invoke(session));
    require(end.getInt("added")==1 && end.getInt("total")==115892);
    require(live.getInt("hits")==2 && live.getInt("online")==1 && live.getInt("added")==1);
    require(live.getInt("baseHits")==1 && live.getInt("learnedHits")==1 && live.getInt("http")==1);
    long[] ns=new long[1000];
    for(int i=0;i<ns.length;i++){
      long t=System.nanoTime();
      require(find.invoke(store,i%2==0?known:novel)!=null);
      ns[i]=System.nanoTime()-t;
    }
    Arrays.sort(ns);
    System.out.println("GTA release check "+end+" "+live+" HTTP="+requests+" warm lookup p95 us="+ns[949]/1000);
    ((Closeable)store).close();
    System.exit(0);
  }
}
