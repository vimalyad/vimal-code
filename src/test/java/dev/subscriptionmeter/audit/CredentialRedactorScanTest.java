package dev.subscriptionmeter.audit;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.assertj.core.api.Assertions.*;

/** The scan that skips to possible starts must give byte-for-byte what plain replaceAll gives. */
class CredentialRedactorScanTest {
    final CredentialRedactor redactor=new CredentialRedactor();
    static final Map<String,Pattern> PATTERNS=new HashMap<>();
    static{
        for(String name:List.of("PRIVATE_KEY","KEYS","BEARER","ASSIGNMENT"))try{
            var field=CredentialRedactor.class.getDeclaredField(name);field.setAccessible(true);PATTERNS.put(name,(Pattern)field.get(null));
        }catch(ReflectiveOperationException e){throw new ExceptionInInitializerError(e);}
    }
    static String reference(String value){
        String r=PATTERNS.get("PRIVATE_KEY").matcher(value).replaceAll("[REDACTED PRIVATE KEY]");
        r=PATTERNS.get("KEYS").matcher(r).replaceAll("[REDACTED]");
        r=PATTERNS.get("BEARER").matcher(r).replaceAll("Bearer [REDACTED]");
        return PATTERNS.get("ASSIGNMENT").matcher(r).replaceAll("$1[REDACTED]");
    }
    static final String[] PIECES={"cuvk_","cudk_","CUVK_","sk-","sk-ant-","sk-proj-","sk-svcacct-","SK-","sm_","ghp_","gho_","ghu_","ghs_","GHR_","github_pat_","AKIA","akia","eyJ","EYJ",".",
        "Bearer","bearer "," BEARER\t","api_key","apikey","API-KEY","access_token","accessToken","refresh-token","password","PassWord","secret","SECRET","=",":"," = ","\"","'",",",";","}"," ","\n","\\","$1","$","_","-",
        "-----BEGIN PRIVATE KEY-----","-----BEGIN RSA PRIVATE KEY-----","-----END PRIVATE KEY-----","-----END RSA PRIVATE KEY-----","tas","pas","s","se","a","ap","é","\u212A","\u017F","漢","\uD83D\uDE00","[REDACTED]"};
    static String piece(Random random){
        if(random.nextInt(3)>0)return PIECES[random.nextInt(PIECES.length)];
        String alphabet="abcXYZ0189_-.~+/=";var out=new StringBuilder();
        for(int n=random.nextInt(50);n>=0;n--)out.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return out.toString();
    }
    @Test void randomTextGivesTheSameResultAsPlainReplacement(){
        var random=new Random(20261229);int redacted=0;
        for(int n=0;n<200_000;n++){
            var text=new StringBuilder();for(int k=random.nextInt(14);k>=0;k--)text.append(piece(random));
            String value=text.toString(),expected=reference(value);
            if(!redactor.text(value).equals(expected))assertThat(redactor.text(value)).as("seeded case %d: %s",n,value).isEqualTo(expected);
            if(!expected.equals(value))redacted++;
        }
        assertThat(redacted).isBetween(20_000,199_000);
    }
    @Test void everyKindOfSecretIsStillRemoved(){
        String tail="Ab1_".repeat(12);
        for(String secret:List.of("cuvk_"+tail.substring(0,43),"cudk_"+tail.substring(0,43),"sk-ant-"+tail,"sk-"+tail,"sk-proj-"+tail,"sk-svcacct-"+tail,"sm_"+tail,
                "ghp_"+"a1".repeat(12),"github_pat_"+tail,"AKIA"+"A1".repeat(8),"eyJ"+tail+"."+tail+"."+tail,"-----BEGIN EC PRIVATE KEY-----\nabc\n-----END EC PRIVATE KEY-----"))
            for(String shown:List.of(secret,"x"+secret+"\n","{\"k\":\""+secret+"\"}"))
                assertThat(redactor.text(shown)).isEqualTo(reference(shown)).doesNotContain(secret).contains("[REDACTED");
        assertThat(redactor.text("Authorization: bearer abc.def==")).isEqualTo("Authorization: Bearer [REDACTED]");
        for(String name:List.of("api_key","api-key","apikey","access_token","refresh-token","password","SECRET"))
            assertThat(redactor.text("my "+name+"=hunter2 ok")).isEqualTo("my "+name+"=[REDACTED] ok");
    }
    @Test void cleanTextIsReturnedAsIs(){
        String clean="plain task-list text with passages, access and references ".repeat(50);
        assertThat(redactor.text(clean)).isSameAs(clean);
        for(String s:List.of("","s","sk","pa"))assertThat(redactor.text(s)).isEqualTo(s);
    }
    /** Manual: -Dredactor.samples=<dir of text files>. Compares whole files and reports time only, never content. */
    @Test @EnabledIfSystemProperty(named="redactor.samples",matches=".+") void localSamplesMatchAndRunFaster()throws Exception{
        long oldTime=0,newTime=0,chars=0;int lines=0,changed=0;
        try(var files=Files.list(Path.of(System.getProperty("redactor.samples")))){
            for(var file:files.sorted().toList())for(String line:Files.readString(file).split("\n")){
                long a=System.nanoTime();String expected=reference(line);long b=System.nanoTime();String actual=redactor.text(line);long c=System.nanoTime();
                assertThat(actual.equals(expected)).as("%s line of %d chars",file.getFileName(),line.length()).isTrue();
                oldTime+=b-a;newTime+=c-b;chars+=line.length();lines++;if(!expected.equals(line))changed++;
            }
        }
        System.out.printf("SAMPLES lines=%d chars=%d changed=%d old=%dms new=%dms%n",lines,chars,changed,oldTime/1_000_000,newTime/1_000_000);
    }
}
