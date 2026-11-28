package id.std.video;
import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.*;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

final class Vault {
 private static final String ALIAS="std_video_vault_v1";
 private final File directory;
 Vault(Context context){directory=new File(context.getFilesDir(),"vault");directory.mkdirs();}
 private synchronized javax.crypto.SecretKey key() throws Exception {
 KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
 if(ks.containsAlias(ALIAS))return (javax.crypto.SecretKey)ks.getKey(ALIAS,null);
 if(directory.list()!=null&&directory.list().length>0)throw new IOException("Vault key missing");
 KeyGenerator g=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
 g.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());return g.generateKey();
 }
 File encrypt(InputStream source) throws Exception {
 Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key());
 File tmp=File.createTempFile("video-",".part",directory);
 try {try(FileOutputStream f=new FileOutputStream(tmp)){f.write(c.getIV());try(CipherOutputStream out=new CipherOutputStream(f,c)){byte[] b=new byte[65536];int n;while((n=source.read(b))!=-1)out.write(b,0,n);}}
 File result=new File(directory,tmp.getName().replace(".part",".enc"));if(!tmp.renameTo(result))throw new IOException("Commit failed");return result;
 }finally{if(tmp.exists())tmp.delete();}
 }
 void decrypt(File source,OutputStream destination) throws Exception {
 if(!directory.equals(source.getCanonicalFile().getParentFile())||!source.getName().endsWith(".enc"))throw new IOException("Invalid vault file");
 try(DataInputStream in=new DataInputStream(new FileInputStream(source))){byte[] iv=new byte[12];in.readFully(iv);Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,iv));byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1){byte[] decoded=c.update(b,0,n);if(decoded!=null)destination.write(decoded);}byte[] last=c.doFinal();if(last!=null)destination.write(last);}
 }
}
