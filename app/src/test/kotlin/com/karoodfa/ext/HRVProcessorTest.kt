package com.karoodfa.ext
import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.*
class HRVProcessorTest {
 @Test fun testSitAndEx() {
  val h1=HRVProcessor(); val g1=Random(7L); var t=0.0; var ph=0.0
  while(t<130.0){ val br=13.0+2.2*sin(2*PI*0.035*t); val ri=(723.0+24.0*sin(ph)+20.0*sin(2*PI*0.085*t)+g1.nextGaussian()*6.0).roundToInt(); t+=ri/1000.0; ph+=2*PI*(br/60.0)*(ri/1000.0); h1.addRR(ri.toDouble(),5000000L+(t*1000).toLong()) }
  assertFalse(h1.dfaLowQuality); assertFalse(h1.respirationLowQuality)
  val h2=HRVProcessor(); val g2=Random(42L); t=0.0; var k=0
  while(t<140.0){ var rr=428.6+14.0*sin(2*PI*0.11*t)+0.95*sin(2*PI*0.52*t)+g2.nextGaussian()*0.45; if(k==190)rr-=55.0; if(k==191)rr+=55.0; val ri=rr.roundToInt(); t+=ri/1000.0; k++; h2.addRR(ri.toDouble(),1000000L+(t*1000).toLong()) }
  assertTrue(h2.dfaAlpha1>0.55); assertTrue(abs(h2.respirationRate-31.2)<2.5)
 }
}
