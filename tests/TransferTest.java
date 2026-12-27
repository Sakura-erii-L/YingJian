package com.yingjian.ar;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import java.nio.file.*;
public final class TransferTest {
    static void check(boolean b){ if(!b)throw new AssertionError(); }
    static void reject(byte[] data)throws Exception{
        try{Transfer.unpack(new ByteArrayInputStream(data), new ByteArrayOutputStream());}
        catch(Exception e){return;}throw new AssertionError("invalid archive accepted");
    }
    public static void main(String[] args)throws Exception{
        Path dir=Paths.get(args[0]);
        byte[] photo=Files.readAllBytes(dir.resolve("lake.jpg")),media=Files.readAllBytes(dir.resolve("lake.mp4"));
        ByteArrayOutputStream bytes=new ByteArrayOutputStream(),out=new ByteArrayOutputStream();
        Transfer.pack(new Transfer.Item("湖畔来信",true,false,photo),new ByteArrayInputStream(media),bytes);
        byte[] archive=bytes.toByteArray();
        Transfer.Item x=Transfer.unpack(new ByteArrayInputStream(archive),out);
        check(x.title.equals("湖畔来信")&&!x.audio&&x.cover&&Arrays.equals(photo,x.image)&&Arrays.equals(media,out.toByteArray()));
        reject(Arrays.copyOf(archive,archive.length/2));
        archive[archive.length/2]^=8;reject(archive);
        bytes.reset();
        try(ZipOutputStream z=new ZipOutputStream(bytes)){
            z.putNextEntry(new ZipEntry("../card.json"));z.write(1);z.closeEntry();
        }
        reject(bytes.toByteArray());
        System.out.println("TransferTest passed: video and JPEG round trip, truncation, corruption, unsafe entry");
    }
}
