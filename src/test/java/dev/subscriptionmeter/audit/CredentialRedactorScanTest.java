package dev.subscriptionmeter.audit;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The scan that skips to possible starts must give byte-for-byte what plain replaceAll gives. */
class CredentialRedactorScanTest {
    final CredentialRedactor redactor=new CredentialRedactor();
    // The rules as plain patterns, written out here on purpose: the redactor must keep giving exactly what these give.
    static final Pattern SENSITIVE=Pattern.compile("(?i).*(authorization|cookie|api[-_]?key|password|passwd|secret|access[-_]?token|refresh[-_]?token|id[-_]?token|credential).*|(?i)^token$");
    static final Pattern KEYS=Pattern.compile("(?i)(?:(?:cuvk|cudk)_[a-z0-9_-]{43}|sk-ant-[a-z0-9_-]{12,}|sk-(?:proj-|svcacct-)?[a-z0-9_-]{20,}|sm_[a-z0-9_-]{30,}|gh[pousr]_[a-z0-9]{20,}|github_pat_[a-z0-9_]{20,}|AKIA[A-Z0-9]{16}|eyJ[a-z0-9_-]+\\.[a-z0-9_-]+\\.[a-z0-9_-]+)");
    static final Pattern BEARER=Pattern.compile("(?i)Bearer\\s+[a-z0-9._~+/-]+=*");
    static final Pattern ASSIGNMENT=Pattern.compile("(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|password|secret)[\\\"']?\\s*[=:]\\s*[\\\"']?)([^\\s\\\"',;}]+)");
    static final Pattern PRIVATE_KEY=Pattern.compile("(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----");
    static String reference(String value){
        String r=PRIVATE_KEY.matcher(value).replaceAll("[REDACTED PRIVATE KEY]");
        r=KEYS.matcher(r).replaceAll("[REDACTED]");
        r=BEARER.matcher(r).replaceAll("Bearer [REDACTED]");
        return ASSIGNMENT.matcher(r).replaceAll("$1[REDACTED]");
    }
    static String shown(String s){return s.chars().mapToObj(c->c<32||c>126?String.format("\\u%04x",c):String.valueOf((char)c)).collect(java.util.stream.Collectors.joining());}
    void same(String value){
        String expected=reference(value),actual=redactor.text(value);
        if(!actual.equals(expected))assertThat(shown(actual)).as("text of %s",shown(value)).isEqualTo(shown(expected));
        boolean sensitive=SENSITIVE.matcher(value).matches();
        if(redactor.sensitive(value)!=sensitive)fail("sensitive(%s) should be %s",shown(value),sensitive);
    }
    /** Every sequence of up to `length` pieces. */
    int all(String[] pieces,int length,String text){
        same(text);int n=1;
        if(length>0)for(String piece:pieces)n+=all(pieces,length-1,text+piece);
        return n;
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
            same(value);
            if(!expected.equals(value))redacted++;
        }
        assertThat(redacted).isBetween(20_000,199_000);
    }
    @Test void everyShortCombinationGivesTheSameResultAsThePlainPatterns(){
        int n=all(new String[]{"eyJ","EyJ","a","_",".","-"," ","\u017F"},6,"");
        n+=all(new String[]{"-----BEGIN ","-----END ","PRIVATE KEY","-----","-","A"," ","\n","\uD83D"},6,"");
        n+=all(new String[]{"PRIVATE KEY-----","-----BEGIN PRIVATE KEY-----","-----END PRIVATE KEY-----","-----BEGIN ","-----END ","B "},6,"");
        n+=all(new String[]{"secret","api_key"," ","\t","=",":","\"","'",",","x"},5,"");
        n+=all(new String[]{"Bearer","bearer"," ","\n","=","x","/","\u00A0"},6,"");
        assertThat(n).isGreaterThan(1_000_000);
    }
    /** `.` stops at each of these, and at nothing else; `$` alone would allow one at the end. */
    static final String[] LINE_BREAKS={"\n","\r","\r\n","\u0085","\u2028","\u2029"};
    @Test void sensitiveNamesMatchThePlainPatternAroundLineBreaks(){
        for(String word:List.of("token","TOKEN","Token","to\u212Aen","secret","\u017Fecret","api-key","API_KEY","apikey","authorization","Cookie","passwd","password","id_token","idtoken","access-token","refreshToken","credentials","tokens","xtoken","name",""))
            for(String before:new String[]{"","x"," ","x-","\uD83D\uDE00","\uD83D","\uDE00","\u000B","\f","\u001C","\u2027","\u0000"})for(String after:new String[]{"","x"," ","\uD83D","\u000B","\f","\u0084","\u202A"}){
                same(before+word+after);
                for(String br:LINE_BREAKS){same(br+before+word+after);same(before+br+word+after);same(before+word+br+after);same(before+word+after+br);same(word+br+word);}
            }
        assertThat(redactor.sensitive("token")).isTrue();
        assertThat(redactor.sensitive("my secret name")).isTrue();
        for(String br:LINE_BREAKS){
            assertThat(redactor.sensitive("token"+br)).isFalse();
            assertThat(redactor.sensitive("secret"+br)).isFalse();
        }
        assertThat(redactor.sensitive("tokens")).isFalse();
        int n=all(new String[]{"token","secret","api","-","_","key","x","\n","\r","\u0085","\u2028","\u2029"},4,"");
        assertThat(n).isGreaterThan(20_000);
        for(int c=0;c<=0xFFFF;c++){same("token"+(char)c);same("secret"+(char)c);same((char)c+"token");same("a"+(char)c+"secret");}
    }
    /** Repeated beginnings, runs and separators: the inputs that make plain patterns rescan. */
    @Test void randomRepetitionGivesTheSameResultAsThePlainPatterns(){
        var random=new Random(20261230);
        for(int n=0;n<60_000;n++){
            var text=new StringBuilder();
            for(int k=random.nextInt(5);k>=0;k--){
                var unit=new StringBuilder();for(int j=random.nextInt(3);j>=0;j--)unit.append(PIECES[random.nextInt(PIECES.length)]);
                text.append(unit.toString().repeat(1+random.nextInt(8)));
            }
            if(random.nextInt(4)==0)text.append(LINE_BREAKS[random.nextInt(LINE_BREAKS.length)]);
            same(text.toString());
        }
    }
    @Test void queriesAndPayloadsFollowTheSameRules(){
        var json=tools.jackson.databind.json.JsonMapper.builder().build();var random=new Random(20261231);
        for(int n=0;n<20_000;n++){
            String name=piece(random)+piece(random),value=piece(random)+piece(random)+piece(random);
            boolean hidden=SENSITIVE.matcher(name).matches();
            assertThat(redactor.payload(json.writeValueAsString(Map.of(name,value)))).isEqualTo(json.writeValueAsString(Map.of(reference(name),hidden?"[REDACTED]":reference(value))));
            String query=java.net.URLEncoder.encode(name,java.nio.charset.StandardCharsets.UTF_8)+"="+java.net.URLEncoder.encode(value,java.nio.charset.StandardCharsets.UTF_8);
            String decodedName=java.net.URLDecoder.decode(query.split("=",2)[0],java.nio.charset.StandardCharsets.UTF_8),decoded=java.net.URLDecoder.decode(query.split("=",2)[1],java.nio.charset.StandardCharsets.UTF_8);
            assertThat(redactor.query(query)).isEqualTo(decodedName+"="+(hidden?"[REDACTED]":reference(decoded)));
        }
    }
    /**
     * A million characters of each shape takes milliseconds; the plain patterns need minutes for the worst of them. The
     * limit is far above the first and far below the second, so a slow build machine passes and a rescan does not.
     */
    @Test void timeStaysInLineWithLengthForAnyRepetition(){
        int size=1_000_000;
        var shapes=new LinkedHashMap<String,String>();
        for(String unit:List.of("eyJ","eyJ.","eyJa.","eyJa.b.","eyJ-","eyJa.b. ","-----BEGIN PRIVATE KEY-----","-----BEGIN PRIVATE KEY----------END PRIVATE KEY ","-----BEGIN ","-----END PRIVATE KEY-----","PRIVATE KEY","-",
                "secret","secret ","secret = ","secret=\"\" ","secret\"","password:'","api_","Bearer","Bearer ","sk-","sk- ","sk-ant-","sm_ ","ghp_ ","github_pat_ ","AKIA ","cuvk_ ","token","api-"," ","=","&","%41"))
            shapes.put(unit,unit.repeat(size/unit.length()));
        shapes.put("eyJ run, dot, eyJ run",shapes.get("eyJ")+"."+shapes.get("eyJ"));
        shapes.put("eyJ run, dot, long part, dot",shapes.get("eyJ")+"."+"a".repeat(size)+".");
        shapes.put("eyJ run, empty part",shapes.get("eyJ")+"..a");
        shapes.put("open key, spaces","-----BEGIN PRIVATE KEY-----"+"-----BEGIN ".repeat(1000)+" ".repeat(size));
        shapes.put("name, spaces","secret"+" ".repeat(size)+"="+"\t".repeat(size));
        shapes.put("Bearer, spaces","Bearer"+" ".repeat(size));
        shapes.forEach((name,text)->assertTimeoutPreemptively(java.time.Duration.ofSeconds(20),()->{
            redactor.text(text);redactor.sensitive(text);redactor.sensitive(text+"\n");redactor.query(text+"%0A="+text);
            redactor.payload("{\"k\":"+quoted(text)+",\""+"secret".repeat(8000)+"\\n\":1}");
        },name));
    }
    static String quoted(String s){return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(s);}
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
