// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Strict bounded, single-volume, flat STORE/DEFLATE profile from PKWARE APPNOTE.
 *  Downloaded archives are fully decoded and CRC checked before admission.
 */
public final class ZipIndex {
    public static final int MAX_ZIP=Integer.MAX_VALUE-64, MAX_MEMBER=Integer.MAX_VALUE-64, MAX_COUNT=4096, MAX_CD=4<<20;
    public static final long MAX_TOTAL=16L<<30;
    public interface Reader extends Closeable {
        int length();
        void read(int at,byte[] target,int size)throws Exception;
        @Override default void close()throws IOException{}
    }
    public interface Sink {void write(byte[] bytes,int n)throws Exception;}
    public static final class Member {
        public final String name;
        public final int method,local,data,packed,size,end;
        public final long crc;
        public final boolean descriptor,zip64Local;
        private final byte[] central;
        Member(String name,int method,int local,int data,int packed,int size,int end,long crc,
               byte[] central,boolean descriptor,boolean zip64Local) {
            this.name=name;this.method=method;this.local=local;this.data=data;this.packed=packed;
            this.size=size;this.end=end;this.crc=crc;this.central=central;
            this.descriptor=descriptor;this.zip64Local=zip64Local;
        }
    }
    public final Member[] members;
    public final int cdStart;
    public final boolean archiveZip64;
    private final byte[] originalTrailer;
    private final Member[] centralOrder;
    private ZipIndex(Member[] members,Member[] centralOrder,int cdStart,boolean archiveZip64,byte[] originalTrailer) {
        this.centralOrder=centralOrder;
        this.members=members;this.cdStart=cdStart;this.archiveZip64=archiveZip64;this.originalTrailer=originalTrailer;
    }
    private static final long SENT=0xffffffffL;
    private static final int EO=0x06054b50,LOC64=0x07064b50,EO64=0x06064b50,
            CD=0x02014b50,LOCAL=0x04034b50,DESC=0x08074b50;
    private static boolean isSafeFlatName(String name) {
        if (name.isEmpty() || name.endsWith(".") || name.endsWith(" ") || name.startsWith(" ")) return false;
        if (name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) return false;
        if (name.getBytes(StandardCharsets.UTF_8).length > 255) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || ":*?\"<>|".indexOf(c) >= 0) return false;
        }
        String stem = name.indexOf('.') >= 0 ? name.substring(0, name.indexOf('.')).trim() : name;
        String upper = stem.toUpperCase(Locale.ROOT);
        return !upper.matches("(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])");
    }
    static void require(boolean ok,String text)throws IOException {if(!ok)throw new IOException(text);}
    private static int u16(byte[] b,int o){return (b[o]&255)|((b[o+1]&255)<<8);}
    private static long u32(byte[] b,int o){return u16(b,o)|(long)u16(b,o+2)<<16;}
    private static long u64(byte[] b,int o){return u32(b,o)|u32(b,o+4)<<32;}
    private static int bounded(long i,int max,String msg)throws IOException{
        require(i>=0 && i<=max,msg);return (int)i;
    }
    static byte[] get(Reader r,int p,int n)throws Exception {
        require(p>=0&&n>=0&&n<=r.length()&&p<=r.length()-n,"Range outside archive");
        byte[] a=new byte[n];if(n>0)r.read(p,a,n);return a;
    }
    private static boolean agrees(long classic,long val,long sent) {return classic==sent||classic==val;}
    private static long[] zip64(byte[] data,int start,int n,boolean size,boolean packed,boolean offset)throws IOException {
        int len=(size?8:0)+(packed?8:0)+(offset?8:0);
        long[] result={-1,-1,-1};
        // ZIP64 and ordinary timestamp/owner metadata can coexist in either
        // order. Accept each known field once; never apply owner or time to disk.
        boolean wide=false,time=false,owner=false;
        for(int j=start;j<start+n;){
            require(start+n-j>=4,"Truncated extra");
            int tag=u16(data,j),fieldSize=u16(data,j+2);j+=4;
            require(fieldSize<=start+n-j,"Truncated extra body");
            if(tag==1&&!wide){
                require(len>0&&fieldSize==len,"Unexpected ZIP64 values");
                int q=j;
                if(size){result[0]=u64(data,q);q+=8;}
                if(packed){result[1]=u64(data,q);q+=8;}
                if(offset)result[2]=u64(data,q);
                wide=true;
            }else if(tag==0x5455&&!time){
                require((fieldSize==1||fieldSize==5||fieldSize==9||fieldSize==13)&&(data[j]&~7)==0,"Timestamp extra");
                time=true;
            }else if(tag==0x7875&&!owner){
                require(fieldSize>=5&&fieldSize<=19&&data[j]==1,"UID/GID extra");
                int uid=data[j+1]&255;
                require(uid>=1&&uid<=8&&uid+3<fieldSize,"UID length");
                int gid=data[j+2+uid]&255;
                require(gid>=1&&gid<=8&&gid==fieldSize-3-uid,"GID length");
                owner=true;
            }else throw new IOException("Unsupported or repeated ZIP metadata");
            j+=fieldSize;
        }
        require(len==0||wide,"Missing ZIP64 field");
        return result;
    }
    public static ZipIndex parse(Reader r)throws Exception {
        int size=r.length();require(size>=22 && size<=MAX_ZIP,"Archive outside supported 2 GiB range");
        byte[] e=get(r,size-22,22);
        require(u32(e,0)==EO && u16(e,20)==0 && u16(e,4)==0 && u16(e,6)==0,
                "Require a single ordinary uncommented end record");
        long count=u16(e,10), diskCount=u16(e,8), cdBytes=u32(e,12), start=u32(e,16);
        int expectedEnd=size-22;
        boolean is64=false;
        if(size>=98) {
            byte[] loc=get(r,size-42,20);
            if(u32(loc,0)==LOC64){
                require(u32(loc,4)==0 && u32(loc,16)==1,"ZIP64 multi-volume declined");
                int pos=bounded(u64(loc,8),size-98,"ZIP64 EOCD position");
                require(pos+56==size-42,"ZIP64 fixed-profile boundary");
                byte[] z=get(r,pos,56);
                require(u32(z,0)==EO64&&u64(z,4)==44&&u16(z,14)>=45&&u16(z,14)<=63&&
                        u32(z,16)==0&&u32(z,20)==0,"Unsupported ZIP64 end profile");
                long n=u64(z,32);
                require(u64(z,24)==n && agrees(count,n,65535)&&agrees(diskCount,n,65535)&&
                        agrees(cdBytes,u64(z,40),SENT)&&agrees(start,u64(z,48),SENT),"ZIP64 and classic end disagree");
                count=n;diskCount=n;cdBytes=u64(z,40);start=u64(z,48);
                expectedEnd=pos;is64=true;
            }
        }
        int num=bounded(count,MAX_COUNT,"Member count bound");
        require(count==diskCount,"Volume member counts disagree");
        int at=bounded(start,expectedEnd,"Central start bound"), bytes=bounded(cdBytes,MAX_CD,"Central length bound");
        require(at+bytes==expectedEnd,"Central boundary mismatch");
        byte[] dir=get(r,at,bytes);
        Member[] members=new Member[num];
        int p=0;long allOut=0;
        Set<String> seen=new HashSet<>();
        for(int i=0;i<num;i++){
            require(p<=bytes-46 && u32(dir,p)==CD,"Incomplete central record");
            int flags=u16(dir,p+8), method=u16(dir,p+10), version=u16(dir,p+6);
            require((method==0||method==8) && (flags&~(method==8?0x80e:0x808))==0 && version<=63,
                    "Encrypted, patched, or unsupported compression");
            int nl=u16(dir,p+28), xl=u16(dir,p+30), comment=u16(dir,p+32), disk=u16(dir,p+34);
            require(nl>0&&nl<=255&&comment==0&&disk==0 && 46+nl+xl<=bytes-p,
                    "Unsupported central name/extra/comment/volume");
            long attr=u32(dir,p+38);
            int made=dir[p+5]&255, unixType=(int)(attr>>>16)&0170000;
            require((attr&16)==0 && (made!=3||unixType==0||unixType==0100000),"Not a regular file");
            byte[] name=Arrays.copyOfRange(dir,p+46,p+46+nl);
            String display=((flags&0x800)!=0?StandardCharsets.UTF_8:StandardCharsets.US_ASCII)
                    .newDecoder().decode(ByteBuffer.wrap(name)).toString();
            require(isSafeFlatName(display) && seen.add(display.toLowerCase(Locale.ROOT)),
                    "Require distinct flat regular file names");
            int n=46+nl+xl;
            long crc=u32(dir,p+16), packed=u32(dir,p+20), raw=u32(dir,p+24), local=u32(dir,p+42);
            long[] extra=zip64(dir,p+46+nl,xl,raw==SENT,packed==SENT,local==SENT);
            if(raw==SENT)raw=extra[0];
            if(packed==SENT)packed=extra[1];
            if(local==SENT)local=extra[2];
            int comp=bounded(packed,MAX_ZIP,"Packed member bound");
            int plain=bounded(raw,MAX_MEMBER,"Decoded member bound");
            require(method!=0||comp==plain,"STORE length mismatch");
            allOut+=plain;require(allOut<=MAX_TOTAL,"Total decoded limit");
            int l=bounded(local,at,"Local offset bound");
            require(l<=at-30,"Local header outside member region");
            byte[] header=get(r,l,30);
            require(u32(header,0)==LOCAL && u16(header,4)<=63 && u16(header,6)==flags &&
                    u16(header,8)==method && u32(header,10)==u32(dir,p+12) && u16(header,26)==nl,
                    "Local and central identity disagree");
            int lx=u16(header,28);
            require(lx<=1024 && l+30+nl+lx<=at,"Local extra bound");
            byte[] remainingHeader=get(r,l+30,nl+lx);
            require(Arrays.equals(name,Arrays.copyOf(remainingHeader,nl)),"Local and central names differ");
            long hs=u32(header,22), hp=u32(header,18), hc=u32(header,14);
            boolean local64=hs==SENT||hp==SENT;
            require(!local64||(hs==SENT&&hp==SENT),"ZIP64 local size pair");
            long[] pair=zip64(remainingHeader,nl,lx,hs==SENT,hp==SENT,false);
            if(hs==SENT)hs=pair[0];
            if(hp==SENT)hp=pair[1];
            boolean descriptor=(flags&8)!=0;
            require((hs==plain||descriptor&&hs==0)&&(hp==comp||descriptor&&hp==0)&&
                    (hc==crc||descriptor&&hc==0),"Local sizes/CRC and central directory differ");
            int data=l+30+nl+lx;
            require(comp<=at-data,"Packed bytes end outside the member region");
            int after=data+comp;
            if(descriptor){
                int delta=local64?24:16;
                require(delta<=at-after,"Incomplete signed data descriptor");
                byte[] d=get(r,after,delta);
                require(u32(d,0)==DESC&&u32(d,4)==crc&&(local64?u64(d,8):u32(d,8))==comp&&
                        (local64?u64(d,16):u32(d,12))==plain,"Signed data descriptor not confirmed");
                after+=delta;
            }
            members[i]=new Member(display,method,l,data,comp,plain,after,crc,Arrays.copyOfRange(dir,p,p+n),
                    descriptor,local64);
            p+=n;
        }
        require(p==bytes,"No unaccounted central bytes");
        // Central entries are not required to be listed in physical order.
        // Reclaim the last physical member, but keep the author's index order
        // in every residual ZIP. Still require a completely contiguous layout.
        Member[] physical=members.clone();
        Arrays.sort(physical,(a,b)->Integer.compare(a.local,b.local));
        int expectedLocal=0;
        for(Member m:physical){
            require(m.local==expectedLocal,"Non-contiguous member region");
            expectedLocal=m.end;
        }
        require(expectedLocal==at,"No unaccounted local bytes");
        return new ZipIndex(physical,members,at,is64,get(r,at,size-at));
    }
    public int prefix(int n){return n==members.length?cdStart:members[n].local;}
    public byte[] trailer(int n)throws IOException {
        require(n>=0&&n<=members.length,"Retained member count");
        if(n==members.length)return originalTrailer.clone();
        int records=0;for(int i=0;i<n;i++)records+=members[i].central.length;
        boolean wide=archiveZip64&&n>0;int offset=prefix(n);
        ByteBuffer b=ByteBuffer.allocate(records+(wide?98:22)).order(ByteOrder.LITTLE_ENDIAN);
        for(Member m:centralOrder)if(m.local<offset)b.put(m.central);
        if(wide){
            b.putInt(EO64).putLong(44).putShort((short)45).putShort((short)45)
                    .putInt(0).putInt(0).putLong(n).putLong(n).putLong(records).putLong(offset);
            b.putInt(LOC64).putInt(0).putLong(offset+records).putInt(1);
        }
        b.putInt(EO).putShort((short)0).putShort((short)0).putShort((short)n).putShort((short)n)
                .putInt(records).putInt(offset).putShort((short)0);
        return b.array();
    }
    public static String packedHash(Reader r,Member m)throws Exception {
        MessageDigest md=Bits.digest();byte[] scratch=new byte[Bits.CHUNK];
        for(int left=m.end-m.local,p=m.local;left>0;){
            int n=Math.min(left,scratch.length);r.read(p,scratch,n);md.update(scratch,0,n);
            p+=n;left-=n;
        }
        return Bits.hex(md.digest());
    }
    public static void decode(Reader r,Member m,Sink sink)throws Exception {
        CRC32 check=new CRC32();byte[] in=new byte[Bits.CHUNK],out=new byte[Bits.CHUNK];
        int decoded=0;
        if(m.method==0){
            for(int p=0;p<m.size;){
                int n=Math.min(in.length,m.size-p);r.read(m.data+p,in,n);
                check.update(in,0,n);sink.write(in,n);p+=n;decoded+=n;
            }
        }else {
            Inflater inf=new Inflater(true);
            int fed=0;
            try{
                while(!inf.finished()){
                    if(inf.needsInput()&&fed<m.packed){
                        int n=Math.min(in.length,m.packed-fed);r.read(m.data+fed,in,n);fed+=n;
                        inf.setInput(in,0,n);
                    }
                    long before=inf.getBytesRead();
                    int n=inf.inflate(out);
                    require(n>0||inf.finished()||inf.getBytesRead()>before,
                            "Missing, stalled or dictionary DEFLATE stream");
                    require(n<=m.size-decoded,"Decoded member exceeded its admitted bounds");
                    if(n>0){check.update(out,0,n);sink.write(out,n);decoded+=n;}
                }
                require(inf.getBytesRead()==m.packed&&fed==m.packed,"Extra or unconsumed compressed bytes");
            }catch(DataFormatException invalid){throw new IOException("Unsupported DEFLATE member",invalid);}
            finally{inf.end();}
        }
        require(decoded==m.size && check.getValue()==m.crc,"Decoded size or CRC did not verify");
    }
}
