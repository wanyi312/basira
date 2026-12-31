import { Button } from 'antd';
import { ArrowLeftOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useNavigate, useParams, useSearchParams } from 'react-router';
import { AssetList } from '../analysis/AssetList';
import { Workbench } from '../analysis/Workbench';

/** 文档情报中心 · 研判工作台：左栏文档列表，中栏原文与译文，右栏分析（与演示系统一致）。 */
export default function DocumentWorkbench() {
  const { id = '' } = useParams();
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const [sp] = useSearchParams();
  const keep = sp.toString() ? `?${sp.toString()}` : '';
  return (
    <div className="basira-wb">
      <AssetList
        kind="document"
        selected={id}
        onSelect={(x) => nav(`/documents/${x}${keep}`)}
        header={
          <Button block icon={<ArrowLeftOutlined />} style={{ marginBlockEnd: 8 }} onClick={() => nav('/documents')}>
            {t('analysis.document.back')}
          </Button>
        }
      />
      <Workbench key={id} kind="document" assetId={id} />
    </div>
  );
}
