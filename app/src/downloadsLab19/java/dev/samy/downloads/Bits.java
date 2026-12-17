// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.UUID;

public final class Bits {
    public static final int CHUNK=32768, PAYLOAD=ZipIndex.MAX_MEMBER;
    private static final String HEX="0123456789abcdef";
    private Bits(){}
    public static void need(boolean ok,String reason)throws IOException {if(!ok)throw new IOException(reason);}
    public static MessageDigest digest(){
        try{return MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    public static String hex(byte[] bytes){
        StringBuilder s=new StringBuilder(bytes.length*2);
        for(byte b:bytes)s.append(HEX.charAt((b>>>4)&15)).append(HEX.charAt(b&15));
        return s.toString();
    }
    public static byte[] unhex(String h)throws IOException{
        need(h!=null && h.matches("[a-f0-9]{64}"),"Expected SHA-256");
        byte[] raw=new byte[32];for(int i=0;i<raw.length;i++)raw[i]=(byte)((HEX.indexOf(h.charAt(i*2))<<4)|HEX.indexOf(h.charAt(i*2+1)));
        return raw;
    }
    public static String sha(byte[] b){return hex(digest().digest(b));}
    public static String uuid(){return UUID.randomUUID().toString();}
    public static boolean token(String s){
        return s!=null&&s.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    }
    public static void read(FileChannel f,long p,byte[] b,int n)throws IOException {
        need(p>=0&&n>=0&&n<=b.length,"Read range");
        ByteBuffer dst=ByteBuffer.wrap(b,0,n);
        while(dst.hasRemaining()){int a=f.read(dst,p);need(a>0,"File changed or read stalled");p+=a;}
    }
    public static void write(FileChannel f,long p,byte[] b,int n)throws IOException{
        need(p>=0&&n>=0&&n<=b.length,"Write range");
        ByteBuffer buf=ByteBuffer.wrap(b,0,n);
        while(buf.hasRemaining()){int a=f.write(buf,p);need(a>0,"File write stalled");p+=a;}
    }
    public static String hash(FileChannel f,long p,long n)throws IOException{
        need(p>=0&&n>=0&&p<=f.size()-n,"File hash range");
        byte[] b=new byte[CHUNK];MessageDigest d=digest();
        while(n>0){int take=(int)Math.min(b.length,n);read(f,p,b,take);d.update(b,0,take);p+=take;n-=take;}
        return hex(d.digest());
    }
}
