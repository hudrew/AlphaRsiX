#property description "AlphaRsiX tester-only fixture parity, no orders"
#include "DialogueFactor.mqh"

#ifdef DF_USE_FROZEN_CONFIG
#include "DialogueFrozenConfig.mqh"
#else
input int TestObservationSeconds=5;
input int TestOutcomeSeconds=10;
input int TestThresholdCents=100;
input DialogueFactorSide TestDirection=DF_BOTH;
input DialogueFactorBand TestBand=DF_ALL;
input int TestQuoteAgeMs=1000;
#endif

const string INPUT_FILE="alpharsix_dialogue_fixture.csv";
const string OUTPUT_FILE="alpharsix_dialogue_signals.csv";
const string STAGE_FILE="alpharsix_dialogue_signals.part";

bool ParseTimestamp(const string text,long &value)
{
   if(StringLen(text)<1 || StringLen(text)>19) return false;
   value=0;
   for(int i=0;i<StringLen(text);i++)
   {
      int digit=StringGetCharacter(text,i)-48;
      if(digit<0 || digit>9 || value>(LONG_MAX-60000-digit)/10) return false;
      value=value*10+digit;
   }
   return value>0;
}

bool ParsePrice(const string text,double &value)
{
   int length=StringLen(text),point=-1;
   if(length<1 || length>24) return false;
   for(int i=0;i<length;i++)
   {
      int ch=StringGetCharacter(text,i);
      if(ch==46 && point<0 && i>0 && i+1<length) point=i;
      else if(ch<48 || ch>57) return false;
   }
   value=StringToDouble(text);
   return MathIsValidNumber(value) && value>0.0;
}

string BandName(const DialogueFactorBand band)
{
   if(band==DF_LOW) return "LOW";
   if(band==DF_MID) return "MID";
   return "HIGH";
}

int ReadFixture(const int source,const int output,DialogueFactor &filter)
{
   if(FileReadString(source)!="utcMs,bid,ask") return -1;
   int rows=0;
   while(!FileIsEnding(source))
   {
      string fields[];
      if(StringSplit(FileReadString(source),',',fields)!=3) return -1;
      long utc_ms;
      double bid,ask;
      if(!ParseTimestamp(fields[0],utc_ms) || !ParsePrice(fields[1],bid) || !ParsePrice(fields[2],ask)) return -1;
      DialogueFactorEvent event;
      DialogueFactorStatus status=filter.OnQuote(utc_ms,bid,ask,event);
      if(status==DF_INVALID) return -1;
      rows++;
      if(status==DF_TRIGGER)
      {
         if(FileWrite(output,event.source_index,event.utc_ms,BandName(event.band),
                      event.direction==DF_LONG ? "LONG" : "SHORT",event.threshold_cents)==0) return -1;
      }
   }
   return rows;
}

int OnInit()
{
   if(!MQLInfoInteger(MQL_TESTER) || MQLInfoInteger(MQL_OPTIMIZATION))
   {
      Print("DialogueFactorTester is restricted to a single Strategy Tester run");
      return INIT_FAILED;
   }
   if(FileIsExist(OUTPUT_FILE) || FileIsExist(STAGE_FILE))
   {
      Print("Use a fresh tester file directory; existing parity evidence is not overwritten");
      return INIT_FAILED;
   }
   DialogueFactor filter;
#ifdef DF_USE_FROZEN_CONFIG
   if(!filter.Configure(DF_FROZEN_OBSERVATION,DF_FROZEN_OUTCOME,DF_FROZEN_THRESHOLD_CENTS,
                        DF_FROZEN_DIRECTION,DF_FROZEN_BAND,DF_FROZEN_QUOTE_AGE_MS)) return INIT_PARAMETERS_INCORRECT;
#else
   if(!filter.Configure(TestObservationSeconds,TestOutcomeSeconds,TestThresholdCents,
                        TestDirection,TestBand,TestQuoteAgeMs)) return INIT_PARAMETERS_INCORRECT;
#endif
   int source=FileOpen(INPUT_FILE,FILE_READ|FILE_TXT|FILE_ANSI,0,CP_UTF8);
   if(source==INVALID_HANDLE) return INIT_FAILED;
   int output=FileOpen(STAGE_FILE,FILE_WRITE|FILE_CSV|FILE_ANSI,',',CP_UTF8);
   if(output==INVALID_HANDLE)
   {
      FileClose(source);
      return INIT_FAILED;
   }
   int rows=-1;
   if(FileWrite(output,"source_index","utcMs","band","direction","thresholdCents")>0)
      rows=ReadFixture(source,output,filter);
   FileClose(source);
   FileClose(output);
   if(rows<=0 || !FileMove(STAGE_FILE,0,OUTPUT_FILE,0))
   {
      Print("Fixture invalid or evidence unavailable; no parity output published");
      return INIT_FAILED;
   }
   Print("DialogueFactor Tester fixture evaluated (input rows=",rows,")");
   return INIT_SUCCEEDED;
}

void OnTick() { }
