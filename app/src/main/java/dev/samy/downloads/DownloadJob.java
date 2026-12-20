// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import static dev.samy.downloads.Bits.*;

/** Single-writer state machine shared by the Android screen and restart tests.
 * All external handles come from the selected SAF grants. No path-based fallback. */
abstract class DownloadJob {
    abstract static class F implements ZipIndex.Reader {
        final String id, volume;
        F(String id,String volume){this.id=id;this.volume=volume;}
        abstract int size() throws Exception;
        public final int length(){try{return size();}catch(Exception e){throw new IllegalStateException(e);}}
        abstract void write(int at,byte[] b,int off,int count)throws Exception;
        abstract void sync()throws Exception;
        abstract void truncate(int n)throws Exception;
    }
    abstract F open(String uri,String mode)throws Exception;
    abstract String create(String folder,String name)throws Exception;
    abstract void syncDir()throws Exception;
    abstract void trust(String uri,boolean tree)throws Exception;
    abstract void say(String line);
    final File directory;
    DownloadJob(File directory){this.directory=directory;}
    File state(){return new File(directory,"bridge.state");}
    private static String safeOutputName(String memberName) {
        String prefix = "KBR-" + UUID.randomUUID() + "-";
        String full = prefix + memberName;
        if (full.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 255) return full;
        int dot = memberName.lastIndexOf('.');
        String ext = (dot > 0 && memberName.length() - dot <= 16) ? memberName.substring(dot) : "";
        String stem = ext.isEmpty() ? memberName : memberName.substring(0, dot);
        int budget = 255 - prefix.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                - ext.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        StringBuilder out = new StringBuilder();
        int used = 0;
        for (int i = 0; i < stem.length(); ) {
            int cp = stem.codePointAt(i);
            String s = new String(Character.toChars(cp));
            int n = s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (used + n > budget) break;
            out.append(s);
            used += n;
            i += Character.charCount(cp);
        }
        return prefix + out + ext;
    }
    Properties load()throws Exception{
        File f=state();Properties s=new Properties();
        if(Files.notExists(f.toPath()))return s;
        need(f.isFile()&&f.length()>65&&f.length()<=2200000,"Invalid private journal");
        byte[] b=Files.readAllBytes(f.toPath());
        need(b[64]==10&&sha(Arrays.copyOfRange(b,65,b.length)).equals(new String(b,0,64,"US-ASCII")),"Private journal checksum mismatch");
        s.load(new ByteArrayInputStream(b,65,b.length-65));
        need("2".equals(s.getProperty("version"))&&token(s.getProperty("token")),"Wrong journal version or ID");
        need(Arrays.asList("FILE","NEXT","OUTPUT","VERIFIED","CUT_INTENT","DONE").contains(s.getProperty("phase")),"Unknown checkpoint");
        int total=number(s,"total"),count=number(s,"count");
        need(total>0&&total<=ZipIndex.MAX_COUNT&&count>=0&&count<=total&&
            (count==total)=="DONE".equals(s.getProperty("phase")),"Invalid checkpoint count");
        trust(uri(s,"src"),false);
        if(!"FILE".equals(s.getProperty("phase")))trust(uri(s,"dir"),true);
        return s;
    }
    void unchanged(Properties s)throws Exception{need(s.equals(load()),"Checkpoint changed");}
    void save(Properties s)throws Exception{
        ByteArrayOutputStream b=new ByteArrayOutputStream();s.store(b,"KArchiver Bridge");
        byte[] v=b.toByteArray();need(v.length<2097152,"Journal bound");
        File tmp=new File(directory,"bridge.tmp");
        try(FileOutputStream o=new FileOutputStream(tmp)){o.write((sha(v)+"\n").getBytes("US-ASCII"));o.write(v);o.getFD().sync();}
        Files.move(tmp.toPath(),state().toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        syncDir();unchanged(s);
    }
    void forget(Properties expected)throws Exception {
        unchanged(expected);
        need(!"CUT_INTENT".equals(expected.getProperty("phase")),"Resume pending cut first");
        Files.delete(state().toPath());syncDir();
    }
    void select(String path)throws Exception {select(path,false);}
    void select(String path,boolean ownsGrant)throws Exception {
        need(load().isEmpty(),"Finish current session first");trust(path,false);
        Properties s=new Properties();
        try(F f=open(path,"r")){
            String h=hash(f,0,f.size());
            ZipIndex z=ZipIndex.parse(f);need(z.members.length>0,"Empty ZIP");
            for(ZipIndex.Member m:z.members)ZipIndex.decode(f,m,(b,n)->{});
            s.setProperty("src",path);s.setProperty("sourceId",f.id);
            if(ownsGrant)s.setProperty("srcGrant","true");
            s.setProperty("sha",h);s.setProperty("token",UUID.randomUUID().toString());
            s.setProperty("version","2");put(s,"count",0);put(s,"total",z.members.length);
            reverifySource(s,f,true);s.setProperty("phase","FILE");save(s);
            say("ZIP ✓ "+z.members.length+" · "+f.size()+" B");
        }
    }
    void folder(String path)throws Exception{folder(path,false);}
    void folder(String path,boolean ownsGrant)throws Exception{
        Properties s=load();need("FILE".equals(s.getProperty("phase")),"Choose ZIP first");
        trust(path,true);s.setProperty("dir",path);
        if(ownsGrant)s.setProperty("dirGrant","true");
        s.setProperty("phase","NEXT");save(s);
    }
    String uri(Properties s,String key){return Objects.requireNonNull(s.getProperty(key));}
    static void hashInto(MessageDigest d,F f,int start,int end)throws Exception{
        byte[] b=new byte[CHUNK];for(int p=start;p<end;){int n=Math.min(end-p,b.length);f.read(p,b,n);d.update(b,0,n);p+=n;}
    }
    static String hash(F f,int start,int end)throws Exception{MessageDigest d=digest();hashInto(d,f,start,end);return hex(d.digest());}
    static byte[] bytes(F f,int at,int n)throws Exception{byte[] b=new byte[n];f.read(at,b,n);return b;}
    void source(Properties s,F f,boolean original)throws Exception{
        need(f.id.equals(s.getProperty("sourceId")),"Source identity changed");
        if(original)need(hash(f,0,f.size()).equals(s.getProperty("sha")),"Source bytes changed");
    }
    void reverifySource(Properties s,F f,boolean original)throws Exception{
        source(s,f,original);try(F g=open(uri(s,"src"),"r")){source(s,g,original);need(f.size()==g.size(),"Source reopen length changed");}
    }
    void dest(Properties s,F f,F a)throws Exception{
        need(a.volume.equals(f.volume),"Different or unverified storage volume");
        need(f.id.equals(s.getProperty("outId"))&&!f.id.equals(a.id),"Output identity changed");
    }
    void checkOut(Properties s,F a)throws Exception{
        try(F o=open(uri(s,"out"),"r")){
            dest(s,o,a);need(o.size()==number(s,"memberSize")&&hash(o,0,o.size()).equals(s.getProperty("outputSha")),"Reopened output differs");
        }
    }
    int number(Properties s,String name){return Integer.parseInt(s.getProperty(name));}
    void put(Properties s,String name,int n){s.setProperty(name,Integer.toString(n));}
    void checkHistory(Properties s,F a)throws Exception{
        for(int i=0;i<Integer.parseInt(s.getProperty("count","0"));i++){
            String k="past."+i+".";
            try(F o=open(uri(s,k+"uri"),"r")){
                need(o.volume.equals(a.volume)&&o.id.equals(s.getProperty(k+"id"))&&!o.id.equals(a.id)&&
                        o.size()==number(s,k+"size")&&hash(o,0,o.size()).equals(s.getProperty(k+"sha")),"Earlier output changed; no new cut");
            }
        }
    }
    void publish()throws Exception{
        Properties s=load();String phase=s.getProperty("phase","");
        need("NEXT".equals(phase)||"OUTPUT".equals(phase),"Not ready to write a new output");
        String su=uri(s,"src"), tree=uri(s,"dir");trust(su,false);trust(tree,true);
        try(F a=open(su,"r")){
            reverifySource(s,a,true);checkHistory(s,a);
            ZipIndex z=ZipIndex.parse(a);need(z.members.length>0&&z.members.length==number(s,"total")-number(s,"count"),"Unexpected entry count");
            ZipIndex.Member m=z.members[z.members.length-1];
            byte[] replacement=z.trailer(z.members.length-1);
            need(m.local+replacement.length<a.size(),"No reduction possible for this member");
            if("NEXT".equals(phase)){
                String name=safeOutputName(m.name);
                unchanged(s);
                String out=create(tree,name);
                try(F f=open(out,"rw")){
                    need(f.size()==0,"Output is not empty; refusing replace");
                    s.setProperty("outId",f.id);dest(s,f,a);
                }
                s.setProperty("out",out);put(s,"memberSize",m.size);s.setProperty("name",name);
                s.setProperty("phase","OUTPUT");save(s);
            }
            MessageDigest expected=digest();
            unchanged(s);
            try(F o=open(uri(s,"out"),"rw")){
                dest(s,o,a);int before=o.size();need(before<=m.size,"Output changed");
                MessageDigest first=digest();int[] p={0};
                // Verify the entire member before appending anything. The same
                // pass can also authenticate the already-published prefix.
                ZipIndex.decode(a,m,(b,n)->{
                    expected.update(b,0,n);
                    int k=Math.max(0,Math.min(n,before-p[0]));
                    first.update(b,0,k);p[0]+=n;
                });
                need(hex(first.digest()).equals(hash(o,0,before)),"Partial output bytes changed");
                need(o.size()==before,"Output length changed");unchanged(s);
                p[0]=0;if(before<m.size)ZipIndex.decode(a,m,(b,n)->{
                    int k=Math.max(0,Math.min(n,before-p[0]));if(k<n)o.write(p[0]+k,b,k,n-k);p[0]+=n;
                });
                o.sync();
            }
            unchanged(s);s.setProperty("outputSha",hex(expected.digest()));
            checkOut(s,a);reverifySource(s,a,true);
            int end=m.local+replacement.length;
            put(s,"boundary",m.local);put(s,"oldSize",a.size());put(s,"newSize",end);
            s.setProperty("patch",Base64.getEncoder().encodeToString(replacement));
            s.setProperty("oldPatch",Base64.getEncoder().encodeToString(bytes(a,m.local,replacement.length)));
            s.setProperty("prefixSha",hash(a,0,m.local));s.setProperty("suffixSha",hash(a,end,a.size()));
            MessageDigest after=digest();hashInto(after,a,0,m.local);after.update(replacement);
            s.setProperty("newSha",hex(after.digest()));s.setProperty("phase","VERIFIED");save(s);
            say("OUTPUT_VERIFIED "+m.name+" SHA256 "+s.getProperty("outputSha")+"; input still "+a.size()+" bytes.");
        }
    }
    void cut()throws Exception{
        Properties s=load();String phase=s.getProperty("phase","");
        need("VERIFIED".equals(phase)||"CUT_INTENT".equals(phase),"No verified output to reclaim");
        String su=uri(s,"src");trust(su,false);
        int boundary=number(s,"boundary"), n=number(s,"newSize"), old=number(s,"oldSize");
        byte[] patch=Base64.getDecoder().decode(s.getProperty("patch")), oldPatch=Base64.getDecoder().decode(s.getProperty("oldPatch"));
        need(boundary>=0&&boundary+patch.length==n&&n<old&&oldPatch.length==patch.length,"Invalid cut window");
        try(F a=open(su,"rw")){
            reverifySource(s,a,"VERIFIED".equals(phase));checkHistory(s,a);checkOut(s,a);
            unchanged(s);
            if("VERIFIED".equals(phase)){s.setProperty("phase","CUT_INTENT");save(s);}
            syncDir();
            int len=a.size();
            if(len==old){
                need(hash(a,0,boundary).equals(s.getProperty("prefixSha"))&&
                        hash(a,n,old).equals(s.getProperty("suffixSha")),"Unrelated packed bytes changed");
                byte[] now=bytes(a,boundary,patch.length);
                int k=0;
                while(k<now.length&&now[k]==patch[k])k++;
                // The original and target trailer are both recorded before
                // touching the source. An interrupted writeback can persist
                // their slices out of order. Admit no third byte values, then
                // recheck both reconstructed hashes before writing any suffix.
                for(int i=k;i<now.length;i++)
                    need(now[i]==oldPatch[i]||now[i]==patch[i],"Unexpected intermediate trailer");
                MessageDigest prior=digest();hashInto(prior,a,0,boundary);prior.update(oldPatch);hashInto(prior,a,n,old);
                need(hex(prior.digest()).equals(s.getProperty("sha")),"Journal does not describe the original");
                MessageDigest next=digest();hashInto(next,a,0,boundary);next.update(patch);
                need(hex(next.digest()).equals(s.getProperty("newSha")),"Wrong target hash");
                checkOut(s,a);reverifySource(s,a,false);unchanged(s);
                if(k<patch.length)a.write(boundary+k,patch,k,patch.length-k);
                a.sync();
                need(a.size()==old&&hash(a,0,n).equals(s.getProperty("newSha"))&&
                    hash(a,n,old).equals(s.getProperty("suffixSha")),"Unexpected bytes before truncate");
                checkOut(s,a);reverifySource(s,a,false);unchanged(s);
                a.truncate(n);
            }else need(len==n,"Unknown archive size on recovery");
            // A previous process may have stopped after ftruncate but before
            // fsync. Observing the requested length is not a durability barrier.
            // Leave CUT_INTENT intact on sync failure, for either recovery path.
            a.sync();
            try(F g=open(su,"r")){
                source(s,g,false);need(g.size()==n&&hash(g,0,n).equals(s.getProperty("newSha")),"Residual mismatch");
                ZipIndex z=ZipIndex.parse(g);checkOut(s,g);unchanged(s);
                need(z.members.length==number(s,"total")-number(s,"count")-1,"Residual member count mismatch");
                int k=Integer.parseInt(s.getProperty("count","0"));String h="past."+k+".";
                s.setProperty(h+"uri",s.getProperty("out"));s.setProperty(h+"id",s.getProperty("outId"));
                s.setProperty(h+"size",s.getProperty("memberSize"));s.setProperty(h+"sha",s.getProperty("outputSha"));
                put(s,"count",k+1);s.setProperty("sha",s.getProperty("newSha"));
                // Recovery bytes belong to this cut only. Do not carry two
                // base64 trailers into every subsequent low-space checkpoint.
                // The old CUT_INTENT remains authoritative until save is durable.
                for(String key:new String[]{"patch","oldPatch","prefixSha","suffixSha",
                        "newSha","oldSize","newSize","boundary","out","outId","memberSize","outputSha"})
                    s.remove(key);
                s.setProperty("phase",z.members.length==0?"DONE":"NEXT");save(s);
                say("CUT_VERIFIED same object "+a.id+"; "+old+" -> "+n+"; remaining "+z.members.length+"; SHA256 "+s.getProperty("sha"));
            }
        }
    }
}

