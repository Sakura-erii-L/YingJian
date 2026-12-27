package com.yingjian.ar;

import android.content.Context;
import android.security.keystore.*;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** Only ciphertext is stored in preferences. The AES key is non-exportable. */
public final class Vault {
    private static final String ALIAS="yj-private-v1";
    private static SecretKey key() throws Exception {
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if(ks.containsAlias(ALIAS))return (SecretKey)ks.getKey(ALIAS,null);
        KeyGenerator gen=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return gen.generateKey();
    }
    public static synchronized void write(Context c,String k,String v) {
        try {
            android.content.SharedPreferences.Editor p=c.getSharedPreferences("secret",0).edit();
            if(v==null||v.isEmpty())p.remove(k);
            else {
                Cipher a=Cipher.getInstance("AES/GCM/NoPadding");a.init(Cipher.ENCRYPT_MODE,key());
                a.updateAAD(k.getBytes(StandardCharsets.UTF_8));
                p.putString(k,Base64.encodeToString(a.getIV(),2)+"."+Base64.encodeToString(a.doFinal(v.getBytes(StandardCharsets.UTF_8)),2));
            }
            if(!p.commit())throw new java.io.IOException();
        }catch(Exception e){throw new IllegalStateException("系统密钥库暂不可用，无法保存授权");}
    }
    public static synchronized String read(Context c,String k){
        try {
            String item=c.getSharedPreferences("secret",0).getString(k,"");
            if(item.isEmpty())return "";
            int at=item.indexOf('.');
            Cipher a=Cipher.getInstance("AES/GCM/NoPadding");
            a.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,Base64.decode(item.substring(0,at),2)));
            a.updateAAD(k.getBytes(StandardCharsets.UTF_8));
            return new String(a.doFinal(Base64.decode(item.substring(at+1),2)),StandardCharsets.UTF_8);
        }catch(Exception e){return "";}
    }
}
