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
 File[] entries(){File[] files=directory.listFiles((dir,name)->name.endsWith(".enc"));return files==null?new File[0]:files;}
 void restore(File source,android.content.Context context,String name,String mime) throws Exception {
 android.content.ContentResolver resolver=context.getContentResolver();
 android.content.ContentValues values=new android.content.ContentValues();
 String safe=new File(name==null?"Recovered.mp4":name).getName();String ext=android.webkit.MimeTypeMap.getFileExtensionFromUrl(safe.replace(" ","%20")).toLowerCase(java.util.Locale.ROOT);String inferred=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);if("avi".equals(ext))inferred="video/x-msvideo";if("mkv".equals(ext))inferred="video/x-matroska";if("mpg".equals(ext)||"mpeg".equals(ext))inferred="video/mpeg";String type=mime!=null&&mime.startsWith("video/")&&!mime.contains("*")?mime:inferred;if(type==null||!type.startsWith("video/"))type="video/mp4";values.put("_display_name",safe);values.put("mime_type",type);values.put("relative_path","Movies/IING STD Restored/");values.put("is_pending",1);
 android.net.Uri target=resolver.insert(android.provider.MediaStore.Video.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY),values);
 if(target==null)throw new IOException("Cannot create destination");
 boolean published=false;
 try {java.security.MessageDigest expected=java.security.MessageDigest.getInstance("SHA-256"),actual=java.security.MessageDigest.getInstance("SHA-256");try(OutputStream out=resolver.openOutputStream(target)){if(out==null)throw new IOException("Cannot open destination");decrypt(source,new java.security.DigestOutputStream(out,expected));}try(InputStream in=resolver.openInputStream(target)){if(in==null)throw new IOException("Cannot verify destination");byte[] buf=new byte[65536];int n;while((n=in.read(buf))!=-1)actual.update(buf,0,n);}if(!java.util.Arrays.equals(expected.digest(),actual.digest()))throw new IOException("Restored file verification failed");
 values.clear();values.put("is_pending",0);if(resolver.update(target,values,null,null)!=1)throw new IOException("Cannot publish destination");published=true;
 }finally{if(!published)resolver.delete(target,null,null);}
 }
 void decrypt(File source,OutputStream destination) throws Exception {
 if(!directory.getCanonicalFile().equals(source.getCanonicalFile().getParentFile())||!source.getName().endsWith(".enc"))throw new IOException("Invalid vault file");
 try(DataInputStream in=new DataInputStream(new FileInputStream(source))){byte[] iv=new byte[12];in.readFully(iv);Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,iv));byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1){byte[] decoded=c.update(b,0,n);if(decoded!=null)destination.write(decoded);}byte[] last=c.doFinal();if(last!=null)destination.write(last);}
 }
}
