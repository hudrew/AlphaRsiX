#ifndef ALPHARSIX_DIALOGUE_FACTOR_MQH
#define ALPHARSIX_DIALOGUE_FACTOR_MQH

// Deterministic signal-only translation of DialogueTickReplay's single-threshold path.
enum DialogueFactorSide { DF_BOTH=0, DF_LONG=1, DF_SHORT=2 };
enum DialogueFactorBand { DF_LOW=0, DF_MID=1, DF_HIGH=2, DF_ALL=3 };
enum DialogueFactorStatus { DF_INVALID=-1, DF_NO_SIGNAL=0, DF_TRIGGER=1 };
#define DF_RANGE_MS 900000
#define DF_MAX_TICKS 100000

struct DialogueFactorEvent
{
   int source_index;
   long utc_ms;
   DialogueFactorBand band;
   DialogueFactorSide direction;
   int threshold_cents;
};

class DialogueFactor
{
private:
   long m_time[];
   double m_mid[];
   int m_lows[],m_highs[];
   int m_size,m_segment,m_ref,m_l_head,m_l_tail,m_h_head,m_h_tail;
   int m_observation_ms,m_outcome_ms,m_age_ms,m_threshold_cents;
   DialogueFactorSide m_direction;
   DialogueFactorBand m_band;
   long m_cooldown;
   bool m_long_below,m_short_below,m_ready;

   void ResetSegment()
   {
      m_segment=m_size;
      m_ref=m_size;
      m_l_head=0; m_l_tail=0; m_h_head=0; m_h_tail=0;
      m_long_below=false; m_short_below=false;
   }

   // Positive finite mids: compute the spacing immediately above as Java Math.ulp does.
   double Ulp(const double value)
   {
      if(value<2.2250738585072014e-308) return DBL_MIN*DBL_EPSILON;
      double exponent=MathFloor(MathLog(value)/MathLog(2.0));
      double base=MathPow(2.0,exponent);
      if(base>value) base/=2.0;
      else if(base*2.0<=value) base*=2.0;
      return base*2.2204460492503131e-16;
   }

   // Band extrema exclude the current input row, including rows at equal timestamps.
   int Band(const long utc_ms,const double current)
   {
      long from=utc_ms-DF_RANGE_MS;
      while(m_l_head<m_l_tail && m_time[m_lows[m_l_head]]<from) m_l_head++;
      while(m_h_head<m_h_tail && m_time[m_highs[m_h_head]]<from) m_h_head++;
      if(m_l_head==m_l_tail || m_h_head==m_h_tail) return -1;
      double low=m_mid[m_lows[m_l_head]],high=m_mid[m_highs[m_h_head]];
      if(low==high) return -1;
      double pos=(current-low)/(high-low);
      return pos<1.0/3.0 ? DF_LOW : (pos<2.0/3.0 ? DF_MID : DF_HIGH);
   }

   DialogueFactorSide Observe(const long utc_ms,const double current)
   {
      double reference=m_mid[m_ref],delta=current-reference;
      double roundoff=2.0*MathMax(Ulp(current),Ulp(reference));
      double threshold=(double)m_threshold_cents/100.0;
      DialogueFactorSide result=DF_BOTH;
      if(m_direction!=DF_SHORT)
      {
         bool below=delta+roundoff<threshold;
         if(!below && m_long_below && utc_ms>m_cooldown)
         {
            result=DF_LONG;
            m_cooldown=utc_ms+m_outcome_ms;
         }
         m_long_below=below;
      }
      if(m_direction!=DF_LONG)
      {
         bool below=-delta+roundoff<threshold;
         if(!below && m_short_below && utc_ms>m_cooldown)
         {
            result=DF_SHORT;
            m_cooldown=utc_ms+m_outcome_ms;
         }
         m_short_below=below;
      }
      return result;
   }

   void Add(const long utc_ms,const double mid)
   {
      m_time[m_size]=utc_ms; m_mid[m_size]=mid;
      while(m_l_tail>m_l_head && m_mid[m_lows[m_l_tail-1]]>=mid) m_l_tail--;
      while(m_h_tail>m_h_head && m_mid[m_highs[m_h_tail-1]]<=mid) m_h_tail--;
      m_lows[m_l_tail++]=m_size;
      m_highs[m_h_tail++]=m_size;
      m_size++;
   }

public:
   DialogueFactor() { m_ready=false; }

   // Integer USD cents remove locale and threshold quantization ambiguity.
   bool Configure(const int observation_seconds,const int outcome_seconds,const int threshold_cents,
                  const DialogueFactorSide direction,const DialogueFactorBand band,const int quote_age_ms)
   {
      m_ready=false;
      if((observation_seconds!=5 && observation_seconds!=10) || (outcome_seconds!=10 && outcome_seconds!=30)
         || threshold_cents<1 || threshold_cents>10000 || direction<DF_BOTH || direction>DF_SHORT
         || band<DF_LOW || band>DF_ALL || quote_age_ms<100 || quote_age_ms>2000) return false;
      if(ArrayResize(m_time,DF_MAX_TICKS)!=DF_MAX_TICKS || ArrayResize(m_mid,DF_MAX_TICKS)!=DF_MAX_TICKS
         || ArrayResize(m_lows,DF_MAX_TICKS)!=DF_MAX_TICKS || ArrayResize(m_highs,DF_MAX_TICKS)!=DF_MAX_TICKS)
         return false;
      m_size=0; m_cooldown=0;
      ResetSegment();
      m_observation_ms=observation_seconds*1000; m_outcome_ms=outcome_seconds*1000;
      m_threshold_cents=threshold_cents; m_direction=direction; m_band=band; m_age_ms=quote_age_ms;
      m_ready=true;
      return true;
   }

   DialogueFactorStatus OnQuote(const long utc_ms,const double bid,const double ask,DialogueFactorEvent &event)
   {
      if(!m_ready || m_size>=DF_MAX_TICKS || utc_ms<=0 || utc_ms>LONG_MAX-60000
         || !MathIsValidNumber(bid) || !MathIsValidNumber(ask) || bid<=0.0 || ask<bid || ask>1000000.0
         || (m_size>0 && utc_ms<m_time[m_size-1]))
      {
         m_ready=false;
         return DF_INVALID;
      }
      if(m_size>0 && utc_ms-m_time[m_size-1]>m_age_ms) ResetSegment();
      double current=bid+(ask-bid)/2.0;
      long target=utc_ms-m_observation_ms;
      while(m_ref+1<m_size && m_time[m_ref+1]<=target) m_ref++;
      int band=Band(utc_ms,current);
      DialogueFactorSide side=DF_BOTH;
      if(m_segment<m_size && utc_ms-m_time[m_segment]>=DF_RANGE_MS && m_ref<m_size
         && band>=0 && target-m_time[m_ref]<=m_age_ms)
         side=Observe(utc_ms,current);
      else
      {
         m_long_below=false;
         m_short_below=false;
      }

      // A crossing in a different band still consumes the shared per-threshold cooldown.
      event.source_index=m_size;
      Add(utc_ms,current);
      if(side==DF_BOTH || (m_band!=DF_ALL && (int)m_band!=band)) return DF_NO_SIGNAL;
      event.utc_ms=utc_ms;
      event.band=(DialogueFactorBand)band;
      event.direction=side;
      event.threshold_cents=m_threshold_cents;
      return DF_TRIGGER;
   }
};
#endif
