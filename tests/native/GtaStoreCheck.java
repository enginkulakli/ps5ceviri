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
    stats.getMethod("translated",Integer.TYPE).invoke(session,1);
    cls.getMethod("save",String.class,String.class,stats).invoke(store,en,tr,session);
    return tr;
  }
  static void bench(Object store, Method find, String version) throws Exception {
    String[] categories={"exact","lower","segment","absent","learned"};
    String[] inputs={"Signal is beeping near this fishing spot.",
      "signal is beeping near this fishing spot.", "Think it's a fancy waterfront one.",
      "The crimson lighthouse test 82749 is ready.", "Follow the silver balloon 32748."};
    long[][] ns=new long[inputs.length][1500];
    int[] matches=new int[inputs.length];
    for (int round=-300;round<1500;round++) {
      for (int j=0;j<inputs.length;j++) {
        int i=(j+round+300)%inputs.length;
        long start=System.nanoTime();
        Object value=find.invoke(store,inputs[i]);
        long duration=System.nanoTime()-start;
        if(round<0) continue;
        ns[i][round]=duration;
        if(value!=null) matches[i]++;
      }
    }
    for(int i=0;i<inputs.length;i++){
      Arrays.sort(ns[i]);
      System.out.println("GTA compare "+version+" "+categories[i]+" hits="+matches[i]+
        " p50/p95 ns "+ns[i][749]+" "+ns[i][1424]);
    }
    require(matches[0]==1500 && matches[3]==0 && matches[4]==1500);
  }
  // Call the installed production gate and the Android mode resolver. Only
  // the decoder observations are fixtures. Change the selection while open.
  static void checkReturnMode() throws Exception {
    Class<?> mode=Class.forName(PKG+"TranslationMode");
    Class<?> gate=Class.forName(PKG+"core.GtaPhoneGate");
    Class<?> hit=Class.forName(PKG+"core.GtaPhoneDetector$Hit");
    Class<?> rect=Class.forName(PKG+"core.FrameRect");
    Object screen=rect.getConstructor(double.class,double.class,double.class,double.class)
        .newInstance(.57,.2,.22,.59);
    Object good=hit.getConstructor(rect,boolean.class,boolean.class,boolean.class,boolean.class,int.class,boolean.class)
        .newInstance(screen,true,true,true,false,97,false);
    Object phone=mode.getField("PHONE").get(null);
    Object sub=mode.getField("SUBTITLE").get(null), full=mode.getField("FULLSCREEN").get(null);
    Object g=gate.getConstructor().newInstance();
    Method observe=gate.getMethod("observe",hit,long.class);
    Method resolve=Class.forName(PKG+"RemoteSubtitlePipelineKt").getMethod("resolveMode",gate,mode);
    Object parser=Class.forName(PKG+"TranslationOptions").getField("Companion").get(null);
    Method parse=parser.getClass().getMethod("parse",String.class);
    Object manual=parse.invoke(parser,"{\"mode\":\"phone\"}");
    require(manual.getClass().getMethod("getMode").invoke(manual)==phone);
    require(resolve.invoke(null,g,phone)==phone);
    System.out.println("35 installed: manual phone selection without any detector hit");
    long t=0;
    for(int i=0;i<100;i++){
      Object before=(i%2==0?sub:full), after=(i%2==0?full:sub);
      require(resolve.invoke(null,g,before)==before);
      for(int j=0;j<6;j++){observe.invoke(g,good,t);t+=33;}
      require(resolve.invoke(null,g,before)==phone && resolve.invoke(null,g,after)==phone);
      for(int j=0;j<12;j++){observe.invoke(g,null,t);t+=33;}
      require(resolve.invoke(null,g,after)==after);
    }
    Class<?> detectorType=Class.forName(PKG+"core.GtaPhoneDetector");
    Object detector=detectorType.getConstructor().newInstance();
    Method detect=detectorType.getMethod("detect",java.nio.ByteBuffer.class,int.class,int.class,
        int.class,int.class,int.class,int.class);
    Method observeFrame=gate.getMethod("observeFrame",hit,long.class,detectorType);
    byte[] opening=new byte[512*288];
    Arrays.fill(opening,(byte)142);
    byte[] closed=opening.clone();
    for(int y=58;y<=235;y++) Arrays.fill(opening,y*512+308,y*512+396,(byte)227);
    byte[] still=opening.clone();
    Arrays.fill(opening,48*512+344,48*512+360,(byte)52);
    for(Object selected:new Object[]{sub,full}){
      for(int i=0;i<60;i++){
        byte[] sample=i<3?opening:i<53?still:closed;
        Object detected=detect.invoke(detector,java.nio.ByteBuffer.wrap(sample),512,288,512,1,0,0);
        observeFrame.invoke(g,detected,t,detector);
        if(i>=2 && i<53) require(resolve.invoke(null,g,selected)==phone);
        t+=100;
      }
      require(resolve.invoke(null,g,selected)==selected);
    }
    System.out.println("35 installed: still opening, stationary hold with missing slot, close and return in both modes");
    System.out.println("35 installed resolver: 100 open/close cycles, both main modes, selection changed during chat");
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
    boolean baseline="34".equals(args[2]);
    try(ZipFile apk=new ZipFile(args[1])) {
      for (String name : new String[]{"gta28.bin","gta28.bits"}) {
        try(InputStream raw=apk.getInputStream(apk.getEntry("assets/"+name));
            InputStream in=name.endsWith(".bin")?new GZIPInputStream(raw):raw;
            FileOutputStream out=new FileOutputStream(new File(args[0],name.replace(".bin",".sqlite")))) {
          byte[] buffer=new byte[65536]; int n;
          while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
        }
      }
    }
    Class<?> cls=Class.forName(PKG+"GtaStore"), stats=Class.forName(PKG+"GtaSession");
    Constructor<?> ctor=cls.getConstructor(File.class,File.class);
    Object session=stats.getConstructor().newInstance();
    File shared=new File(args[3],"gta-learned-v1.sqlite");
    Object compare=ctor.newInstance(base,shared);
    String old="Follow the silver balloon 32748.", saved="Gümüş balonu takip et 32748.";
    if (baseline) cls.getMethod("save",String.class,String.class,stats).invoke(compare,old,saved,session);
    require(saved.equals(cls.getMethod("find",String.class).invoke(compare,old)));
    bench(compare,cls.getMethod("find",String.class),args[2]);
    ((Closeable)compare).close();
    if (baseline) { System.exit(0); return; }
    System.out.println("GTA 34 learned row reopened by installed 35");
    Class<?> options=Class.forName(PKG+"TranslationOptions");
    Object companion=options.getField("Companion").get(null);
    Method parse=companion.getClass().getMethod("parse",String.class);
    for (boolean google:new boolean[]{false,true}) {
      for (String mode:new String[]{"phone","subtitle","fullscreen"}) {
        Object config=parse.invoke(companion,"{\"engine\":\"package\",\"mode\":\""+mode+"\",\"packageGoogle\":"+google+"}");
        require("package".equals(options.getMethod("getEngineKey").invoke(config)));
        require(Boolean.valueOf(google).equals(options.getMethod("getCloudEnabled").invoke(config)));
      }
    }
    checkReturnMode();
    session=stats.getConstructor().newInstance();
    Object store=ctor.newInstance(base,extra);
    Method counts=cls.getMethod("counts"), find=cls.getMethod("find",String.class);
    require("Sanırım lüks bir sahil evi.".equals(find.invoke(store,"Think it's a fancy waterfront one.")));
    require("Tamam, ev Vela Rota Drive üzerinde.".equals(find.invoke(store,"Alright, the house's off Vela Rota Drive.")));
    require("Lucia: Skoru ben tutacağım. Hiç baskı yok.".equals(find.invoke(store,"Lucia: I'll keep score. No pressure.")));
    require("Bunu halledebilir misin?".equals(find.invoke(store,"You got this?")));
    for (String ambiguous : new String[]{"You got it", "Stick to the plan", "Workin on it!", "You want the vault"}) {
      require(find.invoke(store,ambiguous)==null);
    }
    require("Anladın mı?".equals(find.invoke(store,"You got it?")));
    require("Nihayet.".equals(find.invoke(store,"'Bout time,")));
    String[] shown={
      "Oh really? Who told you that? Mami, come on. Dumb muscle.",
      "You'll get an advance as soon as the job's done, Ten percent completion fee.",
      "Obviously I can't give it all at once.",
      "Fifteen percent? When we got the most dangerous jobs on the crew?",
      "Your cut, for the both of you, maybe I'll give you fifteen percent.",
      "Valentina's got to work her magic, but that ain't quick.",
      "That's gonna feel heavy when it lands in your pockets.",
      "Fifteen percent of five to eight point five million"
    };
    for (String en:shown) {
      String first=(String)find.invoke(store,en);
      require(first!=null && first.equals(find.invoke(store,en.replace(",","").replace('.',','))));
    }
    require(find.invoke(store,shown[1]).equals("İş biter bitmez avansını alacaksın. Yüzde on tamamlama ücreti."));
    System.out.println("35: all eight screenshot lines and their punctuation variants resolved locally");
    JSONObject start=new JSONObject((String)counts.invoke(store));
    require(start.getInt("base")==458915 && start.getInt("added")==0);
    String known="Signal is beeping near this fishing spot.", novel="The crimson lighthouse test 82749 is ready.";
    require(translate(store,session,known).startsWith("Balık") && requests==0);
    String tr=translate(store,session,novel);
    require(tr.equals("Kırmızı deniz feneri testi 82749 hazır.") && requests==1);
    cls.getMethod("save",String.class,String.class,stats).invoke(store,"  "+novel,tr,session);
    ((Closeable)store).close();
    store=ctor.newInstance(base,extra);
    String variant="The crimson lighthouse test, 82749 is ready,";
    require(translate(store,session,variant).equals(tr) && requests==1);
    require(tr.equals(find.invoke(store,novel)));
    cls.getMethod("save",String.class,String.class,stats).invoke(store,variant,"Değişmemeli",session);
    require(tr.equals(find.invoke(store,variant)));
    require(find.invoke(store,variant.replace("82749","82750"))==null);
    JSONObject end=new JSONObject((String)counts.invoke(store));
    JSONObject live=new JSONObject((String)stats.getMethod("snapshot").invoke(session));
    require(end.getInt("added")==1 && end.getInt("total")==458916);
    require(live.getInt("hits")==2 && live.getInt("online")==1 && live.getInt("added")==1);
    require(live.getInt("baseHits")==1 && live.getInt("learnedHits")==1 && live.getInt("http")==1);
    String initial=(String)stats.getMethod("diagnostic").invoke(session);
    require(initial.contains("4.3.0 (35)") && initial.contains(",HTTP_SEND,1,") && initial.contains(",ONLINE_OK,1,"));
    stats.getMethod("configure",Boolean.TYPE).invoke(session,false);
    stats.getMethod("configure",Boolean.TYPE).invoke(session,true);
    require(((String)stats.getMethod("diagnostic").invoke(session)).contains(",HTTP_SEND,1,"));
    System.out.println("35 trace retained real HTTP_SEND and ONLINE_OK through stop/start");
    for(int i=0;i<1610;i++)stats.getMethod("record",String.class,Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE)
        .invoke(session,"SQL_absent",i,0,0,0);
    stats.getMethod("configure",Boolean.TYPE).invoke(session,false);
    String diag=(String)stats.getMethod("diagnostic").invoke(session);
    require(diag.split("\\n").length==1602 && diag.contains("SQL_absent,1609,") && !diag.contains("SQL_absent,9,"));
    require(!diag.contains(novel) && !diag.contains(tr) && !diag.contains("http://"));
    System.out.println("GTA diagnostic ring: 1600 numeric events, no fixture text");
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
