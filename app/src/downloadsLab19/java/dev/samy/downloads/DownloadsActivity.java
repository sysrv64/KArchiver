// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.system.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import static dev.samy.downloads.Bits.*;

/** Only entered from the private lab landing screen. Never process inbound intents. */
public final class DownloadsActivity extends Activity {
    static final int RW=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION, SRC=31, DIR=32;
    static final String EXT="com.android.externalstorage.documents", DOWN="com.android.providers.downloads.documents";
    static final Object LOCK=new Object();
    interface Action {void run()throws Exception;}
    final Button[] buttons=new Button[5];
    TextView title,log;
    Local job;
    Properties shown;
    boolean ru;
    String t(String r,String en){return ru?r:en;}
    public void onCreate(Bundle previous){
        super.onCreate(previous);
        ru="ru".equals(Locale.getDefault().getLanguage());
        job=new Local();
        ScrollView scroll=new ScrollView(this);
        LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);l.setPadding(24,24,24,64);
        scroll.addView(l);setContentView(scroll);
        title=new TextView(this);title.setTextSize(18);l.addView(title);
        TextView intro=new TextView(this);intro.setText(t(
            "Локальный ZIP до 1 ГиБ, STORE или DEFLATE, до 128 файлов без папок. Нужны место для следующего файла и запас под журнал. Для проверки используйте копию.",
            "Local ZIP up to 1 GiB, STORE or DEFLATE, up to 128 flat files. Allow room for the next file and journal. Test with a disposable copy."));l.addView(intro);
        make(l,0,t("Выбрать ZIP из Загрузок","Choose Downloads ZIP"),()->pick(SRC));
        make(l,1,t("Выбрать папку результатов","Choose output folder"),()->pick(DIR));
        make(l,2,t("Извлечь и проверить один файл","Extract and verify one file"),()->work(job::publish));
        make(l,3,t("Уменьшить ZIP или продолжить","Shrink ZIP or resume"),()->confirm(true));
        make(l,4,t("Закрыть задание","Close job"),()->confirm(false));
        log=new TextView(this);log.setTextIsSelectable(true);l.addView(log);
        work(()->{});
    }
    void make(LinearLayout l,int i,String label,Runnable r){
        Button b=buttons[i]=new Button(this);b.setAllCaps(false);b.setText(label);
        b.setOnClickListener(v->r.run());l.addView(b);
    }
    void render(Properties p){
        shown=p;
        String phase=p.getProperty("phase",""),subject=p.isEmpty()?"Downloads ZIP":DocumentsContract.getDocumentId(Uri.parse(p.getProperty("src")));
        title.setText(subject+"\n"+phase+"  "+p.getProperty("count","0")+" / "+p.getProperty("total","–")+
            ("DONE".equals(phase)?t(" · Готово. ZIP пуст."," · Finished. ZIP is empty."):"")+
            ("CUT_INTENT".equals(phase)?t("\nНужно завершить срез. Не меняйте ZIP и результаты.","\nResume interrupted cut. Leave ZIP and outputs untouched."):""));
        boolean[] active={phase.isEmpty(),phase.equals("FILE"),phase.equals("NEXT")||phase.equals("OUTPUT"),
            phase.equals("VERIFIED")||phase.equals("CUT_INTENT"),!p.isEmpty()&&!phase.equals("CUT_INTENT")};
        for(int i=0;i<active.length;i++){
            buttons[i].setEnabled(active[i]);buttons[i].setVisibility(active[i]?View.VISIBLE:View.GONE);
        }
        if(p.containsKey("name"))log.append(p.getProperty("name")+"\n");
    }
    void confirm(boolean shrink){
        Properties p=shown;
        String text=shrink?DocumentsContract.getDocumentId(Uri.parse(p.getProperty("src")))+"\n"+
            p.getProperty("oldSize")+" → "+p.getProperty("newSize")+" B\n"+p.getProperty("name")+"\n"+
            t("Проверенный файл будет необратимо удалён из ZIP. Android не даёт эксклюзивной блокировки. Закройте другие приложения, которые могут менять ZIP и результаты. При сбое вернитесь сюда для продолжения. Не удаляйте данные KArchiver.",
              "The verified file will be removed from the ZIP permanently. Android does not guarantee exclusive access. Close other apps that could modify the archive or outputs. Return here after interruption. Keep app data intact."):
            t("Удалить запись задания? Файлы останутся как есть, включая неполные. Уже удалённые из ZIP записи не восстановятся.",
              "Forget this job? Existing and partial files will stay as they are. Removed entries will not be restored.");
        new AlertDialog.Builder(this).setMessage(text).setNegativeButton(android.R.string.cancel,null)
            .setPositiveButton(shrink?t("Уменьшить ZIP","Shrink ZIP"):t("Закрыть","Close job"),(d,w)->work(()->{
                job.unchanged(p);
                if(shrink)job.cut();
                else{
                    job.forget(p);
                    for(String key:new String[]{"src","dir"})if(p.containsKey(key)&&"true".equals(p.getProperty(key+"Grant")))
                        try{cr().releasePersistableUriPermission(Uri.parse(p.getProperty(key)),RW);}catch(SecurityException ignored){}
                    runOnUiThread(()->log.setText(""));
                }
            })).show();
    }
    void say(String s){runOnUiThread(()->log.append(s+"\n"));}
    void work(Action a){
        for(Button b:buttons)b.setEnabled(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(()->{synchronized(LOCK){
            try{a.run();}catch(Exception e){say(t("Остановлено. ","Stopped. ")+e);}
            try{Properties p=job.load();runOnUiThread(()->render(p));}
            catch(Exception e){say(t("Журнал недоступен. ","Journal unavailable. ")+e);}
            runOnUiThread(()->getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
        }},"downloads-zip").start();
    }
    void pick(int req){
        Intent i=new Intent(req==SRC?Intent.ACTION_OPEN_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT_TREE);
        if(req==SRC){i.addCategory(Intent.CATEGORY_OPENABLE);i.setType("application/zip");}
        i.addFlags(RW|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        ResolveInfo a=getPackageManager().resolveActivity(i,PackageManager.MATCH_SYSTEM_ONLY);
        if(a==null){say("No system Files picker.");return;}
        i.setPackage(a.activityInfo.packageName);startActivityForResult(i,req);
    }
    @Override protected void onActivityResult(int req,int rc,Intent i){
        super.onActivityResult(req,rc,i);
        if(rc==RESULT_OK&&i!=null&&i.getData()!=null&&(req==SRC||req==DIR))
            work(()->{
                Uri u=i.getData();trust(u,req==DIR);
                for(UriPermission grant:cr().getPersistedUriPermissions())if(u.equals(grant.getUri())){
                    need(grant.isReadPermission()&&grant.isWritePermission(),"Existing read-only grant");
                    if(req==SRC)job.select(u.toString());else job.folder(u.toString());
                    return;
                }
                persist(u,i.getFlags());
                try{
                    if(req==SRC)job.select(u.toString());else job.folder(u.toString());
                    Properties p=job.load();p.setProperty(req==SRC?"srcGrant":"dirGrant","true");job.save(p);
                }catch(Exception failed){
                    if(!u.toString().equals(job.load().getProperty(req==SRC?"src":"dir")))
                        cr().releasePersistableUriPermission(u,RW);
                    throw failed;
                }
            });
    }
    ContentResolver cr(){return getContentResolver();}
    void trust(Uri u,boolean tree)throws Exception{
        String a=u.getAuthority();
        need("content".equals(u.getScheme())&&(EXT.equals(a)||!tree&&DOWN.equals(a)),"Not a stock local storage document");
        ProviderInfo p=getPackageManager().resolveContentProvider(a,0);
        need(p!=null&&(p.applicationInfo.flags&ApplicationInfo.FLAG_SYSTEM)!=0&&
                getPackageManager().checkSignatures("android",p.packageName)==PackageManager.SIGNATURE_MATCH,"Unsigned local provider");
        need(DocumentsContract.isTreeUri(u)==tree,"Wrong document type");
        String id=tree?DocumentsContract.getTreeDocumentId(u):DocumentsContract.getDocumentId(u);
        if(tree)need(id.length()<256&&id.startsWith("primary:")&&!id.equals("primary:")&&!id.contains("..")&&!id.startsWith("primary:Android/")&&
                u.equals(DocumentsContract.buildTreeDocumentUri(EXT,id)),"Choose a primary storage subfolder");
        else {
            String prefix=EXT.equals(a)?"primary:Download/":"raw:/storage/emulated/0/Download/";
            need(u.equals(DocumentsContract.buildDocumentUri(a,id))&&id.startsWith(prefix)&&
                id.substring(prefix.length()).matches("(?i)[^/\\\\\\p{Cntrl}]{1,200}\\.zip"),
                "Choose Internal storage → Download → ZIP (direct local document)");
        }
    }
    void persist(Uri u,int flags)throws Exception{
        need((flags&(RW|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))==(RW|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),"Picker did not grant persistent read/write access");
        cr().takePersistableUriPermission(u,RW);
    }
    static final class Document extends DownloadJob.F {
        final ParcelFileDescriptor p;final FileDescriptor fd;
        Document(ParcelFileDescriptor p,StructStat s)throws Exception{
            super(s.st_dev+":"+s.st_ino,s.st_dev+":"+Os.fstatvfs(p.getFileDescriptor()).f_fsid);
            this.p=p;fd=p.getFileDescriptor();
            need(OsConstants.S_ISREG(s.st_mode)&&s.st_nlink==1&&s.st_ino>0&&s.st_dev!=0,"Unverified regular file");
            Os.lseek(fd,0,OsConstants.SEEK_CUR);
        }
        int size()throws Exception{long n=Os.fstat(fd).st_size;need(n>=0&&n<=ZipIndex.MAX_ZIP,"Unsupported length");return (int)n;}
        @Override public void read(int at,byte[] data,int n)throws Exception{
            int d=0;while(d<n){int x=Os.pread(fd,data,d,n-d,at+d);need(x>0,"Short read");d+=x;}
        }
        void write(int at,byte[] data,int offset,int n)throws Exception{
            int d=0;while(d<n){int x=Os.pwrite(fd,data,offset+d,n-d,at+d);need(x>0,"Short write");d+=x;}
        }
        void truncate(int n)throws Exception{Os.ftruncate(fd,n);}
        void sync()throws Exception{Os.fsync(fd);}
        @Override public void close()throws IOException{p.close();}
    }

    final class Local extends DownloadJob {
        Local(){super(DownloadsActivity.this.getNoBackupFilesDir());}
        void trust(String u,boolean tree)throws Exception{DownloadsActivity.this.trust(Uri.parse(u),tree);}
        void say(String line){DownloadsActivity.this.say(line);}
        F open(String path,String mode)throws Exception{
            Uri u=Uri.parse(path);
            need(EXT.equals(u.getAuthority())||DOWN.equals(u.getAuthority()),"Unexpected provider");
            ParcelFileDescriptor p=cr().openFileDescriptor(u,mode);need(p!=null,"Document unavailable");
            try{return new Document(p,Os.fstat(p.getFileDescriptor()));}catch(Exception e){p.close();throw e;}
        }
        String create(String path,String name)throws Exception{
            Uri tree=Uri.parse(path);String parent=DocumentsContract.getTreeDocumentId(tree);
            Uri folder=DocumentsContract.buildDocumentUriUsingTree(tree,parent);
            String mime=null;
            int dot=name.lastIndexOf('.');
            if(dot>0)mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                name.substring(dot+1).toLowerCase(Locale.ROOT));
            Uri raw=DocumentsContract.createDocument(cr(),folder,mime==null?"application/octet-stream":mime,name);
            need(raw!=null&&EXT.equals(raw.getAuthority()),"Fresh output creation failed");
            String id=DocumentsContract.getDocumentId(raw);
            need(id.equals(parent+"/"+name),"Provider renamed output. No write.");
            return DocumentsContract.buildDocumentUriUsingTree(tree,id).toString();
        }
        void syncDir()throws Exception{
            FileDescriptor d=Os.open(directory.getAbsolutePath(),OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW,0);
            try{need(OsConstants.S_ISDIR(Os.fstat(d).st_mode),"Private journal directory changed");Os.fsync(d);}
            finally{Os.close(d);}
        }
    }
}

