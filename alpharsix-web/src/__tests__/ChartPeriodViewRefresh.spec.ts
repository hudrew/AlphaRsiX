import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { createPinia } from 'pinia';
import ChartPeriodView from '@/components/chart/ChartPeriodView.vue';
import { approvedChartClosedDateKeys } from '@/components/chart/chartClosureCalendar';

const m = vi.hoisted(() => ({ fetch: vi.fn(), emit: new Map<string,(e:any)=>void>(), set: vi.fn(),
  resize: vi.fn(), clear: vi.fn(), dispose: vi.fn() }));
vi.mock('@/api/client', () => ({ fetchDataJson: m.fetch }));
vi.mock('@/utils/echarts', () => ({
  init: () => ({ setOption: m.set, resize: m.resize, clear: m.clear, dispose: m.dispose,
    on: (name: string, cb: (e:any)=>void) => m.emit.set(name,cb) }),
}));
const t = Date.UTC(2026,0,2,0);
const hour = 3600000;
const candles = (n: number, price: number, offset = 0) => Array.from({length:n},(_,i)=>{
  const open = t+(i+offset)*hour*4;
  return {t:open,ct:open+hour*4,closed:true,o:price,h:price+2,l:price-2,c:price};
});
const switches = (runId: string, symbol='XAUUSD') => ({runId,updatedAtUtcMs:t+120*hour,symbols:[{symbol}]});
const payload = (runId:string, bars:unknown[], symbol='XAUUSD') => ({runId,symbol,timeframe:'H4',slice:'all',bars});
let wrapper: ReturnType<typeof open> | undefined;
function open(runId: string) {
  return mount(ChartPeriodView, {props:{mode:'long',symbol:'XAUUSD',manifest:switches(runId),datasetVersion:1},
    global:{plugins:[createPinia()],stubs:{ElCard:{template:'<section><slot name="header"/><slot/></section>'}}}});
}
const deferred = () => {
  let accept!: (v:any)=>void, reject!: (e:Error)=>void;
  const promise = new Promise((yes,no)=>{accept=yes;reject=no;});
  return {promise,accept,reject};
};
beforeEach(()=>{vi.resetAllMocks(); m.emit.clear();});
afterEach(()=>{wrapper?.unmount();wrapper=undefined;});
it('keeps the same-scope chart and honest batch label through failed refresh; restores zoom on success', async () => {
  m.fetch.mockResolvedValueOnce(payload('a',candles(15,2000)));
  wrapper=open('a');
  await flushPromises();
  expect(wrapper.get('.period-details').text()).toContain('2000.00');
  m.emit.get('datazoom')?.({ startValue:2,endValue:5 });

  const bad=deferred();
  m.fetch.mockReturnValueOnce(bad.promise);
  const date=t+130*hour;
  await wrapper.setProps({manifest:{...switches('b'),updatedAtUtcMs:date},datasetVersion:2});
  expect(wrapper.get('[role=status]').text()).toContain('仍显示上次');
  expect(wrapper.text()).toContain('2026-01-07 00:00');
  expect(wrapper.text()).not.toContain('2026-01-07 10:00');
  expect(m.clear).not.toHaveBeenCalled();
  bad.reject(new Error('offline'));
  await flushPromises();
  expect(wrapper.get('.period-details').text()).toContain('2000.00');
  expect(wrapper.get('[role=status]').text()).toContain('仍显示上次');

  m.fetch.mockResolvedValueOnce(payload('b',candles(15,2010,1)));
  await wrapper.findAll('button').find(b => b.text() === '重新读取')!.trigger('click');
  await flushPromises();
  expect(wrapper.get('.period-details').text()).toContain('2010.00');
  expect(wrapper.text()).toContain('2026-01-07 10:00');
  expect(m.set.mock.lastCall?.[0].dataZoom[0]).toMatchObject({startValue:1,endValue:4});
});
it('clears the preceding symbol and ignores the late request from its scope', async () => {
  m.fetch.mockResolvedValueOnce(payload('a',candles(15,2000)));
  wrapper=open('a'); await flushPromises();
  const gold=deferred(), euro=deferred();
  m.fetch.mockReturnValueOnce(gold.promise).mockReturnValueOnce(euro.promise);
  await wrapper.setProps({manifest:switches('b'),datasetVersion:2});
  const signal=m.fetch.mock.lastCall![1];
  await wrapper.setProps({symbol:'EURUSD',manifest:switches('b','EURUSD')});
  expect(signal.aborted).toBe(true);
  expect(wrapper.find('.period-details').exists()).toBe(false);
  gold.accept(payload('b',candles(15,2099))); await flushPromises();
  expect(wrapper.text()).not.toContain('2099.00');
  euro.accept(payload('b',candles(15,2200),'EURUSD')); await flushPromises();
  expect(wrapper.get('.period-details').text()).toContain('2200.00');
});
it('rejects a closure calendar with unknown publication, symbol, source or session',()=>{
  const scope={symbol:'XAUUSD',runId:'a',generation:'a'.repeat(32),sourceId:'source',convention:'NY_17_V2',asOfUtcMs:t};
  const calendar={...scope,schema:'alpharsix.chart-closures.v1',kind:'APPROVED_FULL_SESSION_CLOSURES',
    availableAtUtcMs:t, calendarVersion:'test-v1',closedDateKeys:['2025-12-25']};
  expect([...approvedChartClosedDateKeys(calendar,scope)]).toEqual(['2025-12-25']);
  for(const bad of [{generation:'b'.repeat(32)},{symbol:'XAGUSD'},{sourceId:'other'},{convention:'UTC_24H'},
    {kind:'NEWS_EVENT'},{availableAtUtcMs:t+1},{closedDateKeys:['2025-02-29']},{calendarVersion:''}]) {
    expect(approvedChartClosedDateKeys({...calendar,...bad},scope).size).toBe(0);
  }
});

it('defaults to 0 overlay series and only computes/adds lines when toggled on', async () => {
  m.fetch.mockResolvedValueOnce(payload('one', candles(25, 2000)));
  wrapper = open('one');
  await flushPromises();
  expect(m.set.mock.lastCall?.[0].series.map((s: { type: string }) => s.type)).toEqual(['candlestick']);

  const emaBtn = wrapper.findAll('button').find((b) => b.text().includes('EMA 20/50/200'))!;
  await emaBtn.trigger('click');
  await flushPromises();
  const names = m.set.mock.lastCall?.[0].series.map((s: { name: string }) => s.name);
  expect(names).toContain('EMA20');
  expect(names).not.toContain('Donchian 20 上沿');
});

it('only completes a holiday week with a same-batch full-session closure declaration', async () => {
  const utc = (day: number) => Date.UTC(2026, 0, day);
  const bars = [5,6,8,9].map(day=>({t:utc(day),ct:utc(day+1),o:2000,h:2002,l:1998,c:2001,closed:true}));
  const manifest = { ...switches('one'), updatedAtUtcMs:utc(12), generation:'c'.repeat(32) };
  m.fetch.mockResolvedValueOnce(payload('one',candles(15,2000)));
  wrapper = mount(ChartPeriodView,{props:{mode:'long',symbol:'XAUUSD',manifest,datasetVersion:1},
    global:{plugins:[createPinia()],stubs:{ElCard:{template:'<section><slot name="header"/><slot/></section>'}}}});
  await flushPromises();
  const dayPayload={runId:'one',symbol:'XAUUSD',timeframe:'D1',slice:'all',bars,
     chartCalendar:'UTC_24H',referenceLevels:{sourceId:'verified-source'}};
  m.fetch.mockResolvedValueOnce(dayPayload);
  await wrapper.get('select').setValue('W1');
  await flushPromises();
  expect(wrapper.text()).toContain('没有可验证的完整周期');
  m.fetch.mockResolvedValueOnce({...dayPayload,verifiedClosureCalendar:{schema:'alpharsix.chart-closures.v1',
    kind:'APPROVED_FULL_SESSION_CLOSURES',symbol:'XAUUSD',runId:'one',generation:'c'.repeat(32),sourceId:'verified-source',
    convention:'UTC_24H',calendarVersion:'test-holiday-v1',availableAtUtcMs:utc(5),closedDateKeys:['2026-01-07']}});
  await wrapper.setProps({datasetVersion:2}); await flushPromises();
  expect(wrapper.get('.period-details').text()).toContain('1 根已确认 W1');
});
