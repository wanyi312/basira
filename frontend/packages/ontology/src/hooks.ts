import { api, type OntologyDoc } from '@basira/api';
import { useQuery } from '@tanstack/react-query';
import { useMemo } from 'react';
import { Ontology } from './model';

export const ONTOLOGY_KEY = ['ontology'];

/** 当前发布的本体。很少变化，缓存 10 分钟。 */
export function useOntology(path = '/api/biz/ontology'): Ontology | null {
  const q = useQuery({
    queryKey: [...ONTOLOGY_KEY, path],
    queryFn: () => api.get<OntologyDoc>(path),
    staleTime: 10 * 60_000,
  });
  return useMemo(() => (q.data ? new Ontology(q.data) : null), [q.data]);
}
