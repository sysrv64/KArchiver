// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;
import java.io.*;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import static dev.samy.downloads.Bits.need;

public final class Host extends DownloadJob {
    final String fault;
    int payloadMarker=-1, payloadPasses;
    Host(String fault){super(new File("journal"));this.fault=fault;}
    static String id(Path p,String k)throws Exception{return Files.getAttribute(p,"unix:"+k).toString();}
    final class Local extends F {
        final RandomAccessFile f;
        final boolean source;
        Local(Path p,String mode)throws Exception{
            super(id(p,"dev")+":"+id(p,"ino"),id(p,"dev"));
            f=new RandomAccessFile(p.toFile(),mode);source=p.equals(Paths.get("archive.zip"));
        }
        int size()throws Exception{return Math.toIntExact(f.length());}
        public void read(int at,byte[] bytes,int size)throws Exception{
            if(source&&at==payloadMarker)payloadPasses++;
            f.seek(at);f.readFully(bytes,0,size);
        }
        void write(int at,byte[] b,int off,int n)throws Exception{
            if(source&&fault.equals("later-trailer-slice")){
                // A process interruption normally leaves a written prefix.
                // Disk writeback need not persist the first dirty slice first.
                int start=n/2;
                f.seek(at+start);f.write(b,off+start,n-start);
                sync();Runtime.getRuntime().halt(91);
            }
            boolean stop=fault.equals(source?"mid-patch":"mid-output");
            f.seek(at);f.write(b,off,stop?n/2:n);
            if(stop){sync();Runtime.getRuntime().halt(91);}
        }
        void sync()throws Exception{
            if(source&&fault.equals("unavailable-source-sync"))throw new IOException("Source sync unavailable");
            f.getFD().sync();
            if(!source&&fault.equals("after-output-sync"))Runtime.getRuntime().halt(91);
        }
        void truncate(int n)throws Exception{
            if(fault.equals("before-truncate"))Runtime.getRuntime().halt(91);
            f.setLength(n);
            if(fault.equals("after-truncate-before-sync"))Runtime.getRuntime().halt(91);
            sync();
            if(fault.equals("after-truncate"))Runtime.getRuntime().halt(91);
        }
        public void close()throws IOException{f.close();}
    }
    @Override void save(java.util.Properties next)throws Exception{
        if(fault.equals("post-cut-journal-unavailable")&&
            ("NEXT".equals(next.getProperty("phase"))||"DONE".equals(next.getProperty("phase"))))
            throw new IOException("Cannot write the next checkpoint");
        super.save(next);
    }
    void syncDir()throws Exception{try(FileChannel c=FileChannel.open(directory.toPath())){c.force(true);}}
    void trust(String u,boolean tree)throws Exception{need(u.equals(tree?"out":"archive.zip"),"Wrong test object");}
    F open(String u,String mode)throws Exception{Path p=Paths.get(u);need(Files.isRegularFile(p),"Missing file");return new Local(p,mode);}
    String create(String u,String name)throws Exception{return Files.createFile(Paths.get(u,name)).toString();}
    void say(String line){System.out.println(line);}
    public static void main(String[] args)throws Exception{
        Host job=new Host(args.length>1?args[1]:"");
        switch(args[0]){
            case "select":job.select("archive.zip");job.folder("out");break;
            case "select-owned":job.select("archive.zip",true);break;
            case "folder-owned":job.folder("out",true);break;
            case "publish":job.publish();break;
            case "publish-metered":
                try(F a=job.open("archive.zip","r")){
                    ZipIndex.Member[] members=ZipIndex.parse(a).members;
                    job.payloadMarker=members[members.length-1].data;
                }
                job.publish();
                System.out.println("PAYLOAD_START_READS "+job.payloadPasses);
                break;
            case "cut":job.cut();break;
            case "finish-boundary-fixture":
                // Host-only stress harness. Production still requires separate
                // user actions for publish and cut.
                int count=Integer.parseInt(job.load().getProperty("total"));
                for(int i=0;i<count;i++){job.publish();job.cut();}
                need("DONE".equals(job.load().getProperty("phase")),"Not complete");
                break;
            default:throw new AssertionError();
        }
    }
}
