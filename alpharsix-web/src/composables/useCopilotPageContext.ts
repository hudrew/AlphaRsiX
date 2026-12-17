import {onScopeDispose, watch} from 'vue';
import {useRoute} from 'vue-router';
import {useCopilotContextStore, type CopilotContext, type CopilotPage} from '@/stores/copilotContextStore';

export function useCopilotPageContext(page: CopilotPage, read: () => Omit<CopilotContext,'page'> | undefined) {
  const route = useRoute();
  const store = useCopilotContextStore();
  const source = Symbol(page);
  watch(() => route?.name === page ? read() : undefined, value => {
    if (value) store.publish(source,{page,...value});
    else store.clear(source);
  },{immediate:true, flush:'sync'});
  onScopeDispose(() => store.clear(source));
}
